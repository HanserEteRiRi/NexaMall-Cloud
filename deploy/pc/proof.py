"""Independent, read-only assertions for the isolated Chromium image run."""
from uuid import UUID

from database import require


TRADE = """trade_access.buyer_binding trade.purchase trade.shop_order trade.line trade.outbox
           trade.work trade.payment_review trade.inbox trade.notice trade.isolated
           trade.payment_inbox trade.refund trade.refund_line""".split()
MERCHANT = ["merchant." + table for table in """
    reviewer material business proprietor command application application_category
    application_material decision notification entitlement shop shop_category shop_audit
    employment staff_role role_revision shop_grant staff_audit invitation invite_role
""".split()]


class Proof:
    def __init__(self, db):
        self.db = db
        self.counts = {}
        self._measure("trade", f"""
            SELECT count(*), sum(p.total),
                   (SELECT sum(total) FROM trade.shop_order WHERE shop_id=1),
                   (SELECT sum(total) FROM trade.shop_order WHERE shop_id=2),
                   (SELECT count(*) FROM trade.line WHERE state='NEW'),
                   (SELECT sum(subtotal) FROM trade.line)
              FROM trade.purchase p JOIN trade_access.buyer_binding b USING (buyer_id)
             WHERE b.subject='{db.buyer}' AND b.buyer_id=7 AND b.domain='BUYER'
               AND b.issuer='http://127.0.0.1:9081' AND p.currency='JPY' AND p.phase='PREPARING'
        """, purchases=1, total_jpy=19500, shop_1_jpy=12000, shop_2_jpy=7500, lines=3, lines_jpy=19500)
        self._measure("trade", """
            SELECT (SELECT count(*) FROM trade.purchase), (SELECT count(*) FROM trade_access.buyer_binding),
                   (SELECT count(*) FROM trade.shop_order), (SELECT count(*) FROM trade.line),
                   (SELECT count(*) FROM trade.outbox), (SELECT count(*) FROM trade.work),
                   (SELECT count(*) FROM trade.refund)
        """, all_purchases=1, bindings=1, shop_orders=2, all_lines=3, outbox=0, work=0, refunds=0)
        self.trade = self._digest("trade", TRADE)
        self.before = None
        self.restarted = False

    def _measure(self, db, query, **expected):
        values = self.db.sql(db, query + ";").split("|")
        require(len(values) == len(expected), "Incomplete " + db + " evidence")
        for (name, number), value in zip(expected.items(), values):
            require(value == str(number), "Unexpected " + db + " count: " + name)
            self.counts[name] = int(value)

    def _digest(self, db, relations):
        # Tiny fixtures only. Sort full rows so heap order is irrelevant. Return
        # no credentials or row data from PostgreSQL and never publish digests.
        parts = [f"(SELECT jsonb_agg(to_jsonb(t) ORDER BY to_jsonb(t)) FROM {relation} t)"
                 for relation in relations]
        stmt = f"SELECT encode(sha256(convert_to(jsonb_build_array({','.join(parts)})::text,'UTF8')),'hex');"
        value = self.db.sql(db, stmt)
        require(len(value) == 64, "Missing " + db + " snapshot")
        return value

    def _snapshot(self):
        require(self._digest("trade", TRADE) == self.trade, "Order or binding changed")
        return (self._digest("merchant", MERCHANT),
                self._digest("identity", [
                    "identity.key_binding", "identity.account",
                    f"""(SELECT id, account_id, version, created, revoked, method, label FROM identity.browser
                          WHERE revoked IS NOT NULL OR account_id<>'{self.db.buyer}')"""]))

    def _merchant(self):
        # Resolve actual activated principals, never infer ownership from display names.
        subjects = self.db.sql("identity", """
            SELECT id FROM identity.account WHERE domain='MERCHANT' AND status='ACTIVE'
              AND email_key IN ('owner@example.invalid','employee@example.invalid')
             ORDER BY email_key;
        """).splitlines()
        require(len(subjects) == 2, "Missing merchant principals")
        employee, owner = map(UUID, subjects)
        self._measure("merchant", f"""
            SELECT (SELECT count(*) FROM merchant.reviewer), (SELECT count(*) FROM merchant.business),
                   (SELECT count(*) FROM merchant.application), count(*)
              FROM merchant.application a JOIN merchant.decision d ON d.application=a.id
              JOIN merchant.reviewer r ON r.subject=d.reviewer
              JOIN merchant.proprietor p ON p.subject=a.applicant
              JOIN merchant.entitlement e ON e.business_id=p.business_id AND e.application=a.id
              JOIN merchant.notification n ON n.application=a.id AND n.recipient=p.subject
             WHERE p.subject='{owner}' AND r.subject='{self.db.reviewer}' AND e.code='DIGITAL'
               AND a.purpose='ONBOARD' AND a.version=1 AND d.decision='APPROVED'
        """, reviewers=1, businesses=1, applications=1, approvals=1)
        self._measure("merchant", """
            SELECT count(*),
                   count(*) FILTER (WHERE name='Sample A' AND intent='PAUSED' AND version=2),
                   count(*) FILTER (WHERE name='Sample C' AND intent='OPEN' AND version=1),
                   count(*) FILTER (WHERE closed OR restriction<>'NONE'),
                   (SELECT count(*) FROM merchant.shop_audit),
                   (SELECT count(*) FROM merchant.command WHERE operation='change')
              FROM merchant.shop
        """, shops=2, paused_a_v2=1, untouched_c_v1=1, restrictions=0, shop_audits=1, shop_changes=1)
        self._measure("merchant", f"""
            SELECT (SELECT count(*) FROM merchant.invitation), (SELECT count(*) FROM merchant.employment),
                   (SELECT count(*) FROM merchant.shop_grant),
                   count(*) FILTER (WHERE r.name='OPERATOR' AND g.revoked_at IS NOT NULL),
                   count(*) FILTER (WHERE r.name='READER' AND g.revoked_at IS NULL),
                   (SELECT count(*) FROM merchant.active_action),
                   (SELECT count(*) FROM merchant.active_action a JOIN merchant.shop s ON s.id=a.shop_id
                     WHERE a.subject='{employee}' AND s.name='Sample A' AND a.action='VIEW')
              FROM merchant.invitation i JOIN merchant.employment e ON e.id=i.accepted_by
              JOIN merchant.shop_grant g ON g.invitation_id=i.id AND g.employment_id=e.id
              JOIN merchant.shop s ON s.id=g.shop_id JOIN merchant.staff_role r ON r.id=g.role_id
             WHERE i.inviter='{owner}' AND i.status='ACCEPTED' AND e.subject='{employee}'
               AND e.ended_at IS NULL AND s.name='Sample A' AND r.template
        """, invitations=1, employees=1, grants=2, removed_operator=1, retained_reader=1,
            active_actions=1, employee_view_a=1)
        self._measure("merchant", f"""
            SELECT count(*),
                   count(*) FILTER (WHERE a.action='INVITE' AND a.actor='{owner}'),
                   count(*) FILTER (WHERE a.action='ACCEPT' AND a.actor='{employee}'),
                   count(*) FILTER (WHERE a.action='GRANT' AND a.actor='{employee}' AND s.name='Sample A'),
                   count(*) FILTER (WHERE a.action='PAUSE' AND a.actor='{employee}' AND s.name='Sample A'
                                     AND h.version=2 AND r.name='OPERATOR'),
                   count(*) FILTER (WHERE a.action='REMOVE' AND a.actor='{owner}' AND s.name='Sample A'
                                     AND r.name='OPERATOR')
              FROM merchant.staff_audit a LEFT JOIN merchant.shop s ON s.id=a.shop_id
              LEFT JOIN merchant.staff_role r ON r.id=a.role_id
              LEFT JOIN merchant.shop_audit h ON h.request_id=a.request_id AND h.shop_id=a.shop_id
                   AND h.actor=a.actor AND h.action=a.action
        """, staff_audits=6, invited=1, accepted=1, granted=2, employee_pauses=1, removed=1)

    def before_restart(self):
        require(self.before is None, "Restart baseline already recorded")
        self._merchant()
        self._measure("identity", f"""
            SELECT (SELECT count(*) FROM identity.account),
                   (SELECT count(*) FROM identity.key_binding),
                   (SELECT count(*) FROM identity.account WHERE id='{self.db.reviewer}' AND super_admin
                        AND domain='PLATFORM' AND status='ACTIVE' AND totp IS NOT NULL),
                   (SELECT count(*) FROM identity.browser WHERE revoked IS NOT NULL),
                   (SELECT count(*) FROM identity.browser WHERE account_id='{self.db.buyer}' AND revoked IS NOT NULL),
                   count(*) FILTER (WHERE event='LOGOUT' AND account_id='{self.db.buyer}'),
                   count(*) FILTER (WHERE event='BOUND' AND account_id='{self.db.reviewer}'),
                   count(DISTINCT account_id) FILTER (WHERE event='TOKEN')
              FROM identity.audit
        """, accounts=4, key_bindings=1, bound_reviewers=1, revoked_devices=1, revoked_buyer=1,
            buyer_logouts=1, reviewer_bindings=1, authorized_accounts=4)
        self.before = self._snapshot()
        self.devices = self._digest("identity", ["identity.browser"])

    def after_restart(self):
        require(self.before == self._snapshot(), "Bindings, revocations or merchant state changed on restart")
        require(self.devices == self._digest("identity", ["identity.browser"]), "Devices changed on restart")
        self.restarted = True

    def finish(self):
        require(self.restarted and self.before == self._snapshot(), "Unexpected write after restart")
        self._measure("identity", f"""
            SELECT count(*) FILTER (WHERE event='LOGIN' AND account_id='{self.db.buyer}'),
                   (SELECT count(*) FROM identity.browser WHERE account_id='{self.db.buyer}' AND revoked IS NULL),
                   (SELECT count(DISTINCT account_id) FROM identity.browser WHERE revoked IS NULL),
                   count(*) FILTER (WHERE event='TOKEN')
              FROM identity.audit
        """, buyer_logins=2, active_buyer_devices=1, signed_in_accounts=4,
            tokens=int(self.db.sql("identity", "SELECT count(*) FROM identity.grant_code WHERE redeemed IS NOT NULL;")))
        return dict(self.counts)
