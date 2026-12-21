package com.nexamall.identity;

import static com.nexamall.identity.AccountsIT.ADDRESS;
import static com.nexamall.identity.AccountsIT.MAIL;
import static com.nexamall.identity.VerificationIT.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class CredentialsIT {
    private static Map<String, String> change(String token, String password) {
        return Map.of("token", token, "password", password);
    }

    private static String encoded(JdbcTemplate db, String domain) {
        return db.queryForObject("SELECT password_hash FROM identity.account WHERE domain=?", String.class, domain);
    }

    private static void forgot(IdentityLab lab, IdentityLab.Child app, String email) throws Exception {
        var response = app.post("/buyer/forgot", Map.of("email", email));
        assertEquals(202, response.statusCode());
        assertEquals("ACCEPTED", response.body());
        String id = response.headers().firstValue("X-Request-Id").orElseThrow();
        await(() -> lab.db().queryForObject("SELECT count(*)=1 FROM identity.audit "
                + "WHERE event='RESET_REQUESTED' AND request_id=?::uuid", Boolean.class, id));
    }

    @Test
    void buyerResetLeavesMerchantAndPendingPlatformUnchanged() throws Exception {
        String old = UUID.randomUUID().toString();
        String fresh = UUID.randomUUID().toString();
        String merchant = UUID.randomUUID().toString();
        String platform = PasswordPolicy.encode(UUID.randomUUID().toString());
        try (var lab = new IdentityLab(); var mail = new TestMailbox(); var app = lab.start(mail.options())) {
            var db = lab.db();
            db.update("""
                    INSERT INTO identity.account(id,domain,delivery_email,status,password_hash,credential_version,verified_at)
                    VALUES(gen_random_uuid(),'PLATFORM',?,'AWAITING_BINDING',?,1,now())
                    """, ADDRESS, platform);
            assertEquals(202, app.post("/merchant/register", MAIL).statusCode());
            var other = mail.take();
            assertEquals(200, app.post("/merchant/activate", change(other.token(), merchant)).statusCode());
            String originalMerchant = encoded(db, "MERCHANT");
            assertEquals(202, app.post("/buyer/register", MAIL).statusCode());
            var activation = mail.take();
            forgot(lab, app, ADDRESS);
            forgot(lab, app, "unregistered@example.invalid");
            assertEquals(2, mail.count());
            assertEquals(400, app.post("/buyer/reset", change(activation.token(), old)).statusCode());
            assertEquals(400, app.post("/buyer/activate", change(activation.token(), "short")).statusCode());
            assertEquals(200, app.post("/buyer/activate", change(activation.token(), old)).statusCode());
            assertEquals(400, app.post("/buyer/activate", change(activation.token(), fresh)).statusCode());
            assertEquals(202, app.post("/buyer/register", MAIL).statusCode());
            assertTrue(PasswordPolicy.matches(old, encoded(db, "BUYER")));
            forgot(lab, app, ADDRESS);
            var reset = mail.take();
            assertEquals("RESET", reset.purpose());
            assertEquals(3, mail.count());
            assertEquals(400, app.post("/merchant/reset", change(reset.token(), fresh)).statusCode());
            assertEquals(400, app.post("/buyer/activate", change(reset.token(), fresh)).statusCode());
            assertEquals(404, app.post("/platform/reset", change(reset.token(), fresh)).statusCode());
            assertEquals(0, db.queryForObject("SELECT sum(attempts) FROM identity.challenge", Integer.class));
            var success = app.post("/buyer/reset", change(reset.token(), fresh));
            assertEquals(200, success.statusCode());
            assertEquals("OK", success.body());
            assertTrue(success.headers().firstValue("Set-Cookie").isEmpty());
            assertEquals(400, app.post("/buyer/reset", change(reset.token(), old)).statusCode());
            String updated = encoded(db, "BUYER");
            assertTrue(PasswordPolicy.matches(fresh, updated));
            assertFalse(PasswordPolicy.matches(old, updated));
            assertTrue(originalMerchant.equals(encoded(db, "MERCHANT")));
            assertTrue(platform.equals(encoded(db, "PLATFORM")));
            assertEquals(3, db.queryForObject("""
                    SELECT count(*) FROM identity.account WHERE verified_at IS NOT NULL AND (
                    (domain='BUYER' AND status='ACTIVE' AND credential_version=2) OR
                    (domain='MERCHANT' AND status='ACTIVE' AND credential_version=1) OR
                    (domain='PLATFORM' AND status='AWAITING_BINDING' AND credential_version=1))
                    """, Integer.class));
            assertEquals(1, db.queryForObject("SELECT count(*) FROM identity.audit WHERE event='RESET' AND domain='BUYER'",
                    Integer.class));
            lab.assertRedacted(old, fresh, merchant, originalMerchant, updated, platform, ADDRESS,
                    activation.token(), reset.token(), other.token());
            System.out.println("M7-A.4 domains=3 activated=2 buyerVersion=2 merchantVersion=1 platformPending=1");
        }
    }

    @Test
    void disabledCannotResetEvenWithAnUnexpiredCredential() throws Exception {
        try (var lab = new IdentityLab(); var mail = new TestMailbox(); var app = lab.start(mail.options())) {
            String original = UUID.randomUUID().toString();
            app.post("/buyer/register", MAIL);
            assertEquals(200, app.post("/buyer/activate", change(mail.take().token(), original)).statusCode());
            forgot(lab, app, ADDRESS);
            var link = mail.take();
            assertEquals(1, lab.db().update("UPDATE identity.account SET status='DISABLED' WHERE status='ACTIVE'"));
            VerificationIT.allowResend(lab, "RESET");
            forgot(lab, app, ADDRESS);
            assertEquals(400, app.post("/buyer/reset", change(link.token(), UUID.randomUUID().toString())).statusCode());
            assertEquals(2, mail.count());
            assertTrue(PasswordPolicy.matches(original, encoded(lab.db(), "BUYER")));
            assertTrue(lab.db().queryForObject("SELECT status='DISABLED' AND credential_version=1 FROM identity.account",
                    Boolean.class));
            lab.assertRedacted(ADDRESS, link.token(), original);
        }
    }
}
