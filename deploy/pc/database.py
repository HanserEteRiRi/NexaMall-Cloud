"""One fresh PostgreSQL instance per lab. No credentials in reports or command arguments."""
from pathlib import Path
import secrets
from uuid import uuid4

from manifest import WORKLOADS

HERE = Path(__file__).resolve().parent
VERSIONS = {"identity": 10, "merchant": 11, "trade": 16}
RUNTIME = {db: WORKLOADS[db]["env"]["SPRING_DATASOURCE_USERNAME"] for db in VERSIONS}
MODE = {"identity": "IDENTITY_MODE", "merchant": "MERCHANT_MODE", "trade": "TRADE_ROLE"}


def require(ok, message):
    if not ok:
        raise RuntimeError(message)


def job(db, action):
    if db not in VERSIONS or action not in ("migrate", "prepare") or (db, action) == ("merchant", "prepare"):
        raise ValueError("Invalid database job")
    return {MODE[db]: action,
            "SPRING_DATASOURCE_USERNAME": db + ("_migrate" if action == "migrate" else "_seed"),
            "SPRING_DATASOURCE_URL": WORKLOADS[db]["env"]["SPRING_DATASOURCE_URL"]}


class Databases:
    """The caller supplies a private psql transport and a bounded one-shot image runner."""

    def __init__(self, sql, run):
        self.sql, self.run = sql, run
        self.buyer, self.reviewer = uuid4(), uuid4()
        self.passwords = {}
        self.ready = False

    def create(self):
        self.sql("postgres", "REVOKE ALL ON DATABASE postgres, template1, template0 FROM PUBLIC;")
        for db, app in RUNTIME.items():
            for user in (db + "_migrate", db + "_seed", app):
                password = self.passwords[user] = secrets.token_hex(24)
                self.sql("postgres", f"CREATE ROLE {user} LOGIN PASSWORD '{password}';")
            self.sql("postgres", f"CREATE DATABASE {db} OWNER {db}_migrate;")
            self.sql("postgres", f"REVOKE ALL ON DATABASE {db} FROM PUBLIC; "
                                 f"GRANT CONNECT ON DATABASE {db} TO {db}_seed, {app};")

    def execute(self, db, action, **extra):
        env = job(db, action)
        env.update(extra, SPRING_DATASOURCE_PASSWORD=self.passwords[env["SPRING_DATASOURCE_USERNAME"]])
        self.run(db, env)

    def migrate(self):
        self.ready = False
        versions = {}
        for db, limit in VERSIONS.items():
            self.execute(db, "migrate")
            versions[db] = self.sql(db, "SELECT version FROM public.flyway_schema_history "
                                        "WHERE success ORDER BY installed_rank;").splitlines()
            require(versions[db] == [str(n) for n in range(1, limit + 1)], "Incomplete " + db + " migration")
            if db != "trade":
                self.sql(db, (HERE / "grants" / (db + ".sql")).read_text(encoding="utf-8"))
        self.check_access()
        self.ready = True
        return versions

    def check_access(self):
        for db, app in RUNTIME.items():
            for role in (app, db + "_seed", db + "_migrate"):
                targets = self.sql("postgres", f"""
                    SELECT datname FROM pg_database WHERE datallowconn
                     AND has_database_privilege('{role}',oid,'CONNECT') ORDER BY datname;""")
                require(targets == db, "Database boundary failed for " + role)
            require(self.sql(db, f"""SELECT NOT has_schema_privilege('{app}','{db}','CREATE')
                AND NOT has_table_privilege('{app}','public.flyway_schema_history','INSERT,UPDATE,DELETE');""")
                    == "t", "Runtime can migrate " + db)
        for db, check in {
            "identity": "has_column_privilege('identity_app','identity.account','super_admin','INSERT,UPDATE')",
            "merchant": "has_table_privilege('merchant_app','merchant.reviewer','INSERT,UPDATE,DELETE')",
            "trade": """has_column_privilege('trade_reader','trade.purchase','request','SELECT')
                  OR has_column_privilege('trade_reader','trade.purchase','submit_key','SELECT')
                  OR has_any_column_privilege('trade_reader','trade.purchase','INSERT,UPDATE')
                  OR has_any_column_privilege('trade_reader','trade_access.buyer_binding','INSERT,UPDATE')"""
        }.items():
            require(self.sql(db, "SELECT " + check + ";") == "f", "Unsafe permissions for " + db)

    def prepare(self):
        require(self.ready, "Migrations incomplete")
        self.execute("identity", "prepare", PC_BUYER_ID=str(self.buyer), PC_REVIEWER_ID=str(self.reviewer),
                     IDENTITY_MAIL_PORT="9600")
        # Never infer grants from a submitted email or a directory listing.
        require(self.sql("identity", f"""
            SELECT count(*) FROM identity.account
            WHERE (id='{self.buyer}' AND domain='BUYER' AND delivery_email='orders@example.invalid'
                   AND status='ACTIVE' AND NOT super_admin)
               OR (id='{self.reviewer}' AND domain='PLATFORM' AND delivery_email='review@example.invalid'
                   AND status IN ('AWAITING_BINDING','ACTIVE') AND super_admin);""") == "2",
                "Unverified lab subjects")
        self.execute("trade", "prepare", PC_BUYER_ID=str(self.buyer))
        self.sql("merchant", f"""
            BEGIN;
            INSERT INTO merchant.reviewer(subject) VALUES ('{self.reviewer}') ON CONFLICT DO NOTHING;
            DO $$ BEGIN
              IF (SELECT count(*) FROM merchant.reviewer) <> 1 OR NOT EXISTS
                (SELECT FROM merchant.reviewer WHERE subject='{self.reviewer}' AND domain='PLATFORM'
                    AND issuer='http://127.0.0.1:9081') THEN RAISE EXCEPTION 'reviewer conflict'; END IF;
            END $$;
            COMMIT;""", "merchant_seed")

    def runtime(self, db):
        require(self.ready, "Migrations incomplete")
        return {"SPRING_DATASOURCE_PASSWORD": self.passwords[RUNTIME[db]]}
