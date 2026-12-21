package com.nexamall.identity;

import static com.nexamall.identity.AccountsIT.ADDRESS;
import static com.nexamall.identity.AccountsIT.MAIL;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;

class FactorIT {
    private static final String ROOT = "/auth/merchant/";

    private static void denied(HttpResponse<String> response) {
        assertEquals(401, response.statusCode());
        assertTrue("DENIED".equals(response.body()));
    }

    private static void success(HttpResponse<String> response) {
        assertEquals(200, response.statusCode());
        assertTrue("OK".equals(response.body()));
    }

    private static String pending(IdentityLab lab, HttpResponse<String> response, int sessions) {
        assertEquals(202, response.statusCode());
        assertFalse(response.body().isBlank());
        assertFalse(response.headers().allValues("Set-Cookie").stream().anyMatch(c -> c.startsWith("NM_MERCHANT=")));
        assertEquals(sessions, lab.db().queryForObject("SELECT count(*) FROM identity.browser", Integer.class));
        return response.body();
    }

    private static Map<String, String> proof(String password, String otp) {
        return Map.of("email", ADDRESS, "password", password, "otp", otp);
    }

    private static long step() {
        return Instant.now().getEpochSecond() / 30;
    }

    @Test
    void merchantRequiresFreshTotpAfterEitherFirstFactorAcrossInstances() throws Exception {
        try (var lab = new IdentityLab(); var mail = new TestMailbox(); var a = lab.start(mail.options());
                var b = lab.start(mail.options()); var browser = new Browser()) {
            var db = lab.db();
            String password = UUID.randomUUID().toString();
            LoginIT.active(lab, "MERCHANT", password);
            var credentials = Map.of("email", ADDRESS, "password", password);
            success(browser.post(a, ROOT + "password", credentials));
            denied(browser.post(a, ROOT + "enroll", Map.of("email", ADDRESS, "password", UUID.randomUUID().toString())));
            var enrollment = browser.post(a, ROOT + "enroll", credentials);
            assertEquals(200, enrollment.statusCode());
            byte[] seed = Base64.getDecoder().decode(enrollment.body());
            assertEquals(20, seed.length);

            // Leave enough time for the previous step to remain in the accepted window during binding.
            long remaining = 30_000 - System.currentTimeMillis() % 30_000;
            if (remaining < 5_000) Thread.sleep(remaining);
            long now = step();
            String first = Totp.at(seed, now - 1);
            success(browser.post(b, ROOT + "bind", proof(password, first)));
            var hex = HexFormat.of();
            String stored = db.queryForObject("""
                    SELECT encode(totp,'hex') FROM identity.account
                    WHERE domain='MERCHANT' AND pending IS NULL AND last_step=?
                    """, String.class, now - 1);
            assertTrue(stored != null && stored.length() > seed.length * 2);
            assertFalse(stored.contains(hex.formatHex(seed)));
            assertFalse(stored.contains(hex.formatHex(Base64.getEncoder().encode(seed))));
            assertEquals(1, db.queryForObject("SELECT count(*) FROM identity.browser WHERE revoked IS NOT NULL",
                    Integer.class));

            String ticket = pending(lab, browser.post(a, ROOT + "password", credentials), 1);
            String current = Totp.at(seed, now);
            String next = Totp.at(seed, now + 1);
            success(browser.post(b, ROOT + "totp", Map.of("ticket", ticket, "otp", current)));
            String session = browser.cookie("NM_MERCHANT");
            // An unused step with a spent ticket, then a spent step with a fresh ticket.
            denied(browser.post(a, ROOT + "totp", Map.of("ticket", ticket, "otp", next)));
            String retry = pending(lab, browser.post(b, ROOT + "password", credentials), 2);
            denied(browser.post(a, ROOT + "totp", Map.of("ticket", retry, "otp", current)));

            var flow = browser.post(a, ROOT + "mail", MAIL);
            assertEquals(202, flow.statusCode());
            String code = mail.take().token();
            var email = Map.of("flow", flow.body(), "code", code);
            String emailed = pending(lab, browser.post(b, ROOT + "code", email), 2);
            success(browser.post(a, ROOT + "totp", Map.of("ticket", emailed, "otp", next)));
            String second = browser.cookie("NM_MERCHANT");
            assertFalse(session.equals(second));
            assertEquals(2, db.queryForObject("SELECT count(*) FROM identity.browser WHERE revoked IS NULL",
                    Integer.class));
            denied(browser.post(b, ROOT + "disable", proof(password, next)));
            // Simulate a fresh step for disable only, after checking replay against the unmodified database.
            long fresh = step();
            assertEquals(1, db.update("UPDATE identity.account SET last_step=? WHERE domain='MERCHANT' AND last_step=?",
                    fresh - 1, now + 1));
            String disable = Totp.at(seed, fresh);
            success(browser.post(b, ROOT + "disable", proof(password, disable)));
            assertEquals(0, db.queryForObject("SELECT count(*) FROM identity.browser WHERE revoked IS NULL",
                    Integer.class));
            assertTrue(db.queryForObject("SELECT totp IS NULL FROM identity.account WHERE domain='MERCHANT'",
                    Boolean.class));
            success(browser.post(a, ROOT + "password", credentials));
            lab.assertRedacted(ADDRESS, password, enrollment.body(), first, current, next, ticket, retry, flow.body(),
                    code, emailed, session, second, disable, browser.cookie("NM_MERCHANT"));
        }
    }
}
