package com.nexamall.identity;

import static com.nexamall.identity.AccountsIT.ADDRESS;
import static com.nexamall.identity.AccountsIT.MAIL;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.http.HttpResponse;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;

class LoginIT {
    private static final String PASSWORD = "/auth/buyer/password";
    private static final String SEND = "/auth/buyer/mail";
    private static final String CODE = "/auth/buyer/code";

    static void active(IdentityLab lab, String domain, String password) {
        lab.db().update("""
                INSERT INTO identity.account(id,domain,delivery_email,status,password_hash,credential_version,verified_at)
                VALUES(gen_random_uuid(),?,?,'ACTIVE',?,1,now())
                """, domain, ADDRESS, PasswordPolicy.encode(password));
    }

    private static void denied(HttpResponse<String> response) {
        assertEquals(401, response.statusCode());
        assertTrue("DENIED".equals(response.body()));
    }

    private static void success(HttpResponse<String> response) {
        assertEquals(200, response.statusCode());
        assertTrue("OK".equals(response.body()));
    }

    @Test
    void passwordLockIsSharedAcrossProcessesButIsolatedByDomain() throws Exception {
        try (var lab = new IdentityLab(); var a = lab.start(); var b = lab.start(); var browser = new Browser()) {
            var db = lab.db();
            String buyer = UUID.randomUUID().toString();
            String merchant = UUID.randomUUID().toString();
            var valid = Map.of("email", ADDRESS, "password", buyer);
            var other = Map.of("email", ADDRESS, "password", merchant);
            denied(browser.post(a, PASSWORD, valid));
            db.update("INSERT INTO identity.account(id,domain,delivery_email,status) VALUES(gen_random_uuid(),'BUYER',?,'PENDING')",
                    "pending@example.invalid");
            denied(browser.post(a, PASSWORD, Map.of("email", "pending@example.invalid", "password", buyer)));
            active(lab, "BUYER", buyer);
            active(lab, "MERCHANT", merchant);
            assertEquals(403, browser.postWithoutCsrf(a, PASSWORD, valid).statusCode());
            for (int i = 0; i < 5; i++) denied(browser.post(i % 2 == 0 ? a : b, PASSWORD, other));
            assertTrue(db.queryForObject("""
                    SELECT failures=5 AND blocked_until>now() AND blocked_until<=now()+interval '120 seconds'
                    FROM identity.account WHERE domain='BUYER' AND status='ACTIVE'
                    """, Boolean.class));
            denied(browser.post(b, PASSWORD, valid));
            success(browser.post(b, "/auth/merchant/password", other));
            String merchantCookie = browser.cookie("NM_MERCHANT");
            assertEquals(1, db.update("UPDATE identity.account SET blocked_until=now()-interval '1 second' "
                    + "WHERE blocked_until IS NOT NULL"));
            success(browser.post(a, PASSWORD, valid));
            String buyerCookie = browser.cookie("NM_BUYER");
            assertTrue(merchantCookie.equals(browser.cookie("NM_MERCHANT")));
            assertFalse(merchantCookie.equals(buyerCookie));
            assertTrue(db.queryForObject("""
                    SELECT failures=0 AND blocked_until IS NULL FROM identity.account
                    WHERE domain='BUYER' AND status='ACTIVE'
                    """, Boolean.class));
            db.update("UPDATE identity.account SET status='DISABLED' WHERE domain='BUYER' AND status='ACTIVE'");
            denied(browser.post(b, PASSWORD, valid));
            assertTrue(db.queryForObject("""
                    SELECT count(*) FILTER (WHERE event='LOGIN_LIMITED')=2
                       AND count(*) FILTER (WHERE event='LOGIN_DENIED')=7
                       AND count(*) FILTER (WHERE event='LOGIN')=1
                    FROM identity.audit WHERE domain='BUYER'
                    """, Boolean.class));
            lab.assertRedacted(ADDRESS, "pending@example.invalid", buyer, merchant, merchantCookie, buyerCookie);
        }
    }

    @Test
    void shortCodesAreProtectedBoundExpiringAndSingleUse() throws Exception {
        try (var lab = new IdentityLab(); var mail = new TestMailbox(); var a = lab.start(mail.options());
                var b = lab.start(mail.options()); var browser = new Browser()) {
            var db = lab.db();
            active(lab, "BUYER", UUID.randomUUID().toString());
            active(lab, "MERCHANT", UUID.randomUUID().toString());
            assertEquals(404, browser.post(a, "/auth/platform/mail", MAIL).statusCode());
            var issued = browser.post(a, SEND, MAIL);
            assertEquals(202, issued.statusCode());
            var delivery = mail.take();
            assertTrue("LOGIN".equals(delivery.purpose()) && "BUYER".equals(delivery.domain()));
            String code = delivery.token();
            assertTrue(code.matches("[0-9]{8}"));
            String flow = issued.body();
            String encoded = db.queryForObject("SELECT encoded::text FROM identity.login_code WHERE id=?::uuid",
                    String.class, flow);
            assertTrue(encoded != null && encoded.length() > code.length() && !encoded.contains(code));
            assertEquals(202, browser.post(b, SEND, MAIL).statusCode());
            assertEquals(1, db.queryForObject("SELECT count(*) FROM identity.login_code", Integer.class));
            var proof = Map.of("flow", flow, "code", code);
            denied(browser.post(b, "/auth/merchant/code", proof));
            denied(browser.post(b, CODE, Map.of("flow", UUID.randomUUID().toString(), "code", code)));
            String wrong = (code.startsWith("0") ? "1" : "0") + code.substring(1);
            denied(browser.post(a, CODE, Map.of("flow", flow, "code", wrong)));
            assertEquals(1, db.queryForObject("SELECT attempts FROM identity.login_code WHERE id=?::uuid",
                    Integer.class, flow));
            success(browser.post(b, CODE, proof));
            denied(browser.post(a, CODE, proof));
            assertEquals(1, db.update("UPDATE identity.login_code SET issued=now()-interval '61 seconds' WHERE id=?::uuid",
                    flow));
            var next = browser.post(a, SEND, MAIL);
            assertEquals(202, next.statusCode());
            String expired = mail.take().token();
            assertEquals(1, db.update("UPDATE identity.login_code SET issued=now()-interval '181 seconds' WHERE id=?::uuid",
                    next.body()));
            denied(browser.post(b, CODE, Map.of("flow", next.body(), "code", expired)));
            var merchant = browser.post(b, "/auth/merchant/mail", MAIL);
            assertEquals(202, merchant.statusCode());
            String second = mail.take().token();
            success(browser.post(a, "/auth/merchant/code", Map.of("flow", merchant.body(), "code", second)));
            assertEquals(3, mail.count());
            assertEquals(2, db.queryForObject("SELECT count(*) FROM identity.login_code WHERE consumed", Integer.class));
            assertEquals(2, db.queryForObject("SELECT count(*) FROM identity.browser", Integer.class));
            var last = browser.post(a, SEND, MAIL);
            assertEquals(202, last.statusCode());
            String finalCode = mail.take().token();
            String bad = (finalCode.startsWith("0") ? "1" : "0") + finalCode.substring(1);
            for (int i = 0; i < 5; i++) {
                denied(browser.post(i % 2 == 0 ? b : a, CODE, Map.of("flow", last.body(), "code", bad)));
            }
            assertEquals(5, db.queryForObject("SELECT attempts FROM identity.login_code WHERE id=?::uuid",
                    Integer.class, last.body()));
            db.update("UPDATE identity.account SET blocked_until=now()-interval '1 second' WHERE domain='BUYER'");
            denied(browser.post(a, CODE, Map.of("flow", last.body(), "code", finalCode)));
            lab.assertRedacted(ADDRESS, code, encoded, wrong, expired, second, flow, next.body(), merchant.body(),
                    last.body(), bad, finalCode, browser.cookie("NM_BUYER"), browser.cookie("NM_MERCHANT"));
        }
    }
}
