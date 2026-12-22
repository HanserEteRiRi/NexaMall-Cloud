package com.nexamall.identity;

import static com.nexamall.identity.AccountsIT.ADDRESS;
import static com.nexamall.identity.AccountsIT.MAIL;
import static com.nexamall.identity.IdentityRaceIT.race;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import com.nimbusds.jose.util.JSONObjectUtils;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class CompeteIT {
    private static final String LOCK = "SELECT id FROM identity.account FOR UPDATE";
    private static final String CODE = "/auth/buyer/code";
    private static final String MERCHANT = "/auth/merchant/";
    private static final String SECOND = MERCHANT + "totp";

    private static int winner(List<HttpResponse<String>> pair) {
        int index = pair.getFirst().statusCode() == 200 ? 0 : 1;
        assertEquals(200, pair.get(index).statusCode());
        assertEquals(401, pair.get(1 - index).statusCode());
        assertTrue("OK".equals(pair.get(index).body()));
        assertTrue("DENIED".equals(pair.get(1 - index).body()));
        return index;
    }

    private static void rejected(HttpResponse<String> response) {
        assertTrue(response.statusCode() == 400 || response.statusCode() == 401);
        assertFalse(response.body().contains("access_token") || response.body().contains("id_token"));
    }

    private static String ticket(Browser browser, IdentityLab.Child app, Map<String, String> credentials)
            throws Exception {
        var result = browser.post(app, MERCHANT + "password", credentials);
        assertEquals(202, result.statusCode());
        return result.body();
    }

    private static void committed(JdbcTemplate db, long step, String access, int attempts) {
        assertTrue(db.queryForObject("""
                SELECT count(*)=2 AND count(*) FILTER (WHERE method='email')=1
                    AND count(*) FILTER (WHERE method='pwd+totp')=1
                FROM identity.browser WHERE revoked IS NULL
                """, Boolean.class));
        assertEquals(1, db.queryForObject("SELECT count(*) FROM identity.login_code WHERE consumed AND attempts=1",
                Integer.class));
        assertEquals(0, db.queryForObject("SELECT count(*) FROM identity.step_up", Integer.class));
        assertEquals(step, db.queryForObject("SELECT last_step FROM identity.account WHERE domain='MERCHANT'", Long.class));
        assertTrue(db.queryForObject("""
                SELECT count(*)=1 AND bool_and(redeemed IS NOT NULL AND access_digest=?)
                FROM identity.grant_code
                """, Boolean.class, Login.digest(access)));
        assertTrue(db.queryForObject("""
                SELECT count(*) FILTER (WHERE event='LOGIN' AND domain='BUYER')=1
                    AND count(*) FILTER (WHERE event='LOGIN' AND domain='MERCHANT')=1
                    AND count(*) FILTER (WHERE event='AUTHORIZED')=1
                    AND count(*) FILTER (WHERE event='TOKEN')=1
                    AND count(*) FILTER (WHERE event='STALE_CODE')=?
                    AND count(*) FILTER (WHERE event='LOGIN_DENIED' AND domain='MERCHANT')=?
                    AND count(*) FILTER (WHERE event='STEP_REQUIRED')=?
                FROM identity.audit
                """, Boolean.class, attempts, attempts, attempts + 1));
    }

    @Test
    void queuedProofsCommitOnceAndRemainSpentAfterBothProcessesExit() throws Exception {
        try (var lab = new IdentityLab(); var mail = new TestMailbox(); var left = new Browser(); var right = new Browser()) {
            var db = lab.db();
            String password = Login.random();
            LoginIT.active(lab, "BUYER", Login.random());
            LoginIT.active(lab, "MERCHANT", password);
            var credentials = Map.of("email", ADDRESS, "password", password);
            var pc = new Oidc("buyer");
            var browsers = List.of(left, right);
            Browser buyer, merchant;
            Map<String, String> email;
            String code, access, idToken, seedText, initial, otp, first, second, fresh;
            long step;
            try (var a = lab.start(mail.options()); var b = lab.start(mail.options())) {
                assertNotEquals(a.pid(), b.pid());
                var issued = left.post(a, "/auth/buyer/mail", MAIL);
                assertEquals(202, issued.statusCode());
                email = Map.of("flow", issued.body(), "code", mail.take().token());
                IdentityRaceIT.awaitDelivery(db);
                buyer = browsers.get(winner(race(db, LOCK,
                        () -> left.post(a, CODE, email), () -> right.post(b, CODE, email))));

                code = pc.authorize(buyer, b);
                var exchanges = race(db, LOCK, () -> pc.exchange(left, a, code), () -> pc.exchange(right, b, code));
                int success = exchanges.getFirst().statusCode() == 200 ? 0 : 1;
                access = pc.access(exchanges.get(success));
                idToken = JSONObjectUtils.getString(JSONObjectUtils.parse(exchanges.get(success).body()), "id_token");
                rejected(exchanges.get(1 - success));
                assertEquals(200, buyer.resource(a, "buyer", access));

                var enrollment = left.post(a, MERCHANT + "enroll", credentials);
                assertEquals(200, enrollment.statusCode());
                seedText = enrollment.body();
                byte[] seed = Base64.getDecoder().decode(seedText);
                // Use the forward edge of the allowed window so the replay stays timely across restart.
                step = Instant.now().getEpochSecond() / 30 + 1;
                initial = Totp.at(seed, step - 1);
                otp = Totp.at(seed, step);
                assertEquals(200, left.post(b, MERCHANT + "bind",
                        Map.of("email", ADDRESS, "password", password, "otp", initial)).statusCode());
                first = ticket(left, a, credentials);
                second = ticket(right, b, credentials);
                assertFalse(first.equals(second));
                merchant = browsers.get(winner(race(db, LOCK,
                        () -> left.post(a, SECOND, Map.of("ticket", first, "otp", otp)),
                        () -> right.post(b, SECOND, Map.of("ticket", second, "otp", otp)))));
                committed(db, step, access, 1);
            }
            try (var app = lab.start(mail.options())) {
                fresh = ticket(left, app, credentials);
                assertEquals(401, left.post(app, SECOND, Map.of("ticket", fresh, "otp", otp)).statusCode());
                assertTrue(Instant.now().getEpochSecond() / 30 <= step + 1, "Replay fell outside TOTP window");
                assertEquals(401, right.post(app, CODE, email).statusCode());
                rejected(pc.exchange(left, app, code));
                assertEquals(200, buyer.resource(app, "buyer", access));
                assertEquals(200, buyer.get(app, "/auth/buyer/devices").statusCode());
                assertEquals(200, merchant.get(app, MERCHANT + "devices").statusCode());
                committed(db, step, access, 2);
            }
            lab.assertRedacted(ADDRESS, password, email.get("flow"), email.get("code"), seedText, initial, otp,
                    first, second, fresh, buyer.cookie("NM_BUYER"), merchant.cookie("NM_MERCHANT"),
                    pc.state, pc.nonce, pc.verifier, code, access, idToken);
            System.out.println("M7-B.6 queuedPairs=3 email=1 totp=1 token=1 restartReplaysDenied=3 activeSessions=2");
        }
    }
}
