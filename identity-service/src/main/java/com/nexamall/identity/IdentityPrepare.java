package com.nexamall.identity;

import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import org.apache.ibatis.logging.nologging.NoLoggingImpl;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

/** Only the disposable PC lab has this role. Never register preparation as a server startup hook. */
final class IdentityPrepare {
    private static final String REVIEW = "review@example.invalid";
    private static final String BUYER = "orders@example.invalid";

    private IdentityPrepare() {}

    static void run(Map<String, String> env) {
        String user = env.get("SPRING_DATASOURCE_USERNAME");
        if (!"identity_seed".equals(user) || env.containsKey("IDENTITY_BOOTSTRAP_EMAIL")) {
            throw new IllegalArgumentException("Dedicated preparation role required");
        }
        var buyer = subject(env.get("PC_BUYER_ID"));
        var reviewer = subject(env.get("PC_REVIEWER_ID"));
        int port = Integer.parseInt(env.get("IDENTITY_MAIL_PORT"));
        if (buyer.equals(reviewer) || port < 1 || port > 65535) {
            throw new IllegalArgumentException("Invalid preparation settings");
        }
        var source = new DriverManagerDataSource(Objects.requireNonNull(env.get("SPRING_DATASOURCE_URL")),
                user, Objects.requireNonNull(env.get("SPRING_DATASOURCE_PASSWORD")));
        var db = new JdbcTemplate(source);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        var config = new Configuration(new Environment("prepare", new SpringManagedTransactionFactory(), source));
        config.setLogImpl(NoLoggingImpl.class);
        config.addMapper(IdentityStore.class);
        config.addMapper(Challenges.class);
        var session = new SqlSessionTemplate(new SqlSessionFactoryBuilder().build(config));
        var store = session.getMapper(IdentityStore.class);
        var challenges = session.getMapper(Challenges.class);
        var verification = new Verification(store, challenges, 900, 60);
        var invitation = tx.execute(status -> prepare(db, store, verification, buyer, reviewer));
        if (invitation != null) {
            try (var mail = new LocalMail(port, challenges, store, tx)) {
                mail.deliverNow(invitation);
            }
        }
    }

    private static UUID subject(String value) {
        var id = UUID.fromString(value);
        if (!id.toString().equals(value) || id.version() != 4 || id.variant() != 2) {
            throw new IllegalArgumentException("Expected random subject");
        }
        return id;
    }

    private static Verification.Letter prepare(JdbcTemplate db, IdentityStore store, Verification verification,
                                               UUID buyer, UUID reviewer) {
        if (!Boolean.TRUE.equals(db.queryForObject("""
                SELECT current_user='identity_seed' AND session_user='identity_seed' AND current_database()='identity'
                """, Boolean.class))) throw new IllegalStateException("Unexpected preparation connection");
        int inserted = db.update("""
                INSERT INTO identity.account(id,domain,delivery_email,status,super_admin)
                VALUES (?,'PLATFORM',?,'AWAITING_BINDING',true) ON CONFLICT DO NOTHING
                """, reviewer, REVIEW);
        if (inserted == 0) {
            // Never adopt an unrelated registration or resend a lost bootstrap invitation.
            if (!Boolean.TRUE.equals(db.queryForObject("""
                    SELECT EXISTS(SELECT FROM identity.account WHERE id=? AND domain='BUYER'
                        AND delivery_email=? AND status='ACTIVE' AND NOT super_admin)
                    AND EXISTS(SELECT FROM identity.audit WHERE account_id=? AND event='PC_BUYER_PREPARED')
                    AND EXISTS(SELECT FROM identity.account WHERE id=? AND domain='PLATFORM'
                        AND delivery_email=? AND status IN ('AWAITING_BINDING','ACTIVE') AND super_admin)
                    AND EXISTS(SELECT FROM identity.challenge WHERE account_id=? AND purpose='INVITE'
                        AND (state='USED' OR (state='ISSUED' AND expires_at>clock_timestamp())))
                    AND EXISTS(SELECT FROM identity.audit WHERE account_id=? AND event='MAIL_DELIVERED')
                    """, Boolean.class, buyer, BUYER, buyer, reviewer, REVIEW, reviewer, reviewer))) {
                throw new IllegalStateException("Existing preparation does not match");
            }
            return null;
        }
        int created = db.update("""
                INSERT INTO identity.account(id,domain,delivery_email,status,password_hash,credential_version,verified_at)
                VALUES (?,'BUYER',?,'ACTIVE',?,1,clock_timestamp()) ON CONFLICT DO NOTHING
                """, buyer, BUYER, PasswordPolicy.encode(UUID.randomUUID().toString()));
        if (created != 1) throw new IllegalStateException("Buyer already exists");
        var request = UUID.randomUUID().toString();
        store.audit(request, "BUYER", buyer.toString(), "PC_BUYER_PREPARED");
        var admin = new IdentityStore.Account(reviewer.toString(), "AWAITING_BINDING", REVIEW);
        return Objects.requireNonNull(verification.issue("PLATFORM", "INVITE", admin, request));
    }
}
