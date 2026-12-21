package com.nexamall.identity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class AdminIT {
    private static final String ROOT = "bootstrap@example.invalid";
    private static final String STAFF = "staff@example.invalid";
    private static final String AUTH = "/auth/platform/";

    @Test
    void concurrentBootstrapAndDelegatedInvitationRequireBinding() throws Exception {
        try (var lab = new IdentityLab(); var mail = new TestMailbox(); var browser = new Browser();
             var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var options = new HashMap<>(mail.options());
            options.put("IDENTITY_BOOTSTRAP_EMAIL", ROOT);
            var startup = workers.submit(() -> lab.start(options));
            var app = lab.start(options);
            var peer = startup.get();
            var db = lab.db();
            var invite = mail.take();
            assertEquals("INVITE", invite.purpose());
            assertTrue(ROOT.equals(invite.email()));
            assertEquals(1, db.queryForObject("""
                    SELECT count(*) FROM identity.account WHERE super_admin AND domain='PLATFORM'
                        AND password_hash IS NULL AND status='AWAITING_BINDING'
                    """, Integer.class));
            String password = UUID.randomUUID().toString();
            var credentials = Map.of("email", ROOT, "password", password);
            var staff = Map.of("email", STAFF);
            assertEquals(403, browser.post(peer, AUTH + "invite", staff).statusCode());
            accept(browser, app, peer, invite.token(), credentials);
            login(lab, browser, peer, credentials);
            assertEquals(202, browser.post(app, AUTH + "invite", staff).statusCode());
            var expired = mail.take();
            assertTrue(STAFF.equals(expired.email()));
            assertEquals(1, db.update("""
                    UPDATE identity.challenge SET issued_at=now()-interval '1 hour', expires_at=now()-interval '1 minute'
                    WHERE purpose='INVITE' AND state='ISSUED'
                    """));
            assertEquals(401, browser.post(peer, AUTH + "accept",
                    Map.of("token", expired.token(), "password", password)).statusCode());
            assertEquals(202, browser.post(app, AUTH + "invite", staff).statusCode());
            var replacement = mail.take();
            var second = Map.of("email", STAFF, "password", UUID.randomUUID().toString());
            try (var employee = new Browser()) {
                accept(employee, peer, app, replacement.token(), second);
                login(lab, employee, app, second);
                assertEquals(403, employee.post(peer, AUTH + "invite", Map.of("email", ROOT)).statusCode());
            }
            assertEquals(2, db.queryForObject("""
                    SELECT count(*) FROM identity.audit actor JOIN identity.account a ON actor.account_id=a.id
                    JOIN identity.audit target USING(request_id)
                    WHERE a.super_admin AND actor.event='INVITE_AUTHORIZED' AND target.event='INVITE_ISSUED'
                    """, Integer.class));
            db.update("UPDATE identity.browser SET created=created-interval '6 minutes'");
            assertEquals(403, browser.post(app, AUTH + "invite", staff).statusCode());
            peer.close();
            reset(lab, browser, app, mail, db);
            options.put("IDENTITY_BOOTSTRAP_EMAIL", "replacement@example.invalid");
            try (var restarted = lab.start(options)) {
                assertEquals(200, restarted.get("/health").statusCode());
            }
            assertEquals(2, db.queryForObject("SELECT count(*) FROM identity.account", Integer.class));
            assertEquals(4, mail.count());
            lab.assertRedacted(ROOT, STAFF, invite.token(), expired.token(), replacement.token(), password,
                    second.get("password"));
        }
    }

    private static void accept(Browser browser, IdentityLab.Child app, IdentityLab.Child peer,
                               String token, Map<String, String> credentials) throws Exception {
        var form = Map.of("token", token, "password", credentials.get("password"));
        assertEquals(200, browser.post(app, AUTH + "accept", form).statusCode());
        assertEquals(401, browser.post(peer, AUTH + "accept", form).statusCode());
        assertEquals(401, browser.post(peer, AUTH + "password", credentials).statusCode());
    }

    private static void login(IdentityLab lab, Browser browser, IdentityLab.Child app,
                              Map<String, String> credentials) throws Exception {
        var enrollment = browser.post(app, AUTH + "enroll", credentials);
        assertEquals(200, enrollment.statusCode());
        byte[] seed = Base64.getDecoder().decode(enrollment.body());
        assertEquals(20, seed.length);
        // Leave enough time to submit the previous step before it falls out of the window.
        while (Instant.now().getEpochSecond() % 30 >= 25) Thread.sleep(250);
        long step = Instant.now().getEpochSecond() / 30;
        var binding = new HashMap<>(credentials);
        binding.put("otp", Totp.at(seed, step - 1));
        assertEquals(200, browser.post(app, AUTH + "bind", binding).statusCode());
        var ticket = browser.post(app, AUTH + "password", credentials);
        assertEquals(202, ticket.statusCode());
        String otp = Totp.at(seed, step);
        assertEquals(200, browser.post(app, AUTH + "totp", Map.of("ticket", ticket.body(), "otp", otp)).statusCode());
        lab.assertRedacted(enrollment.body(), ticket.body(), browser.cookie("NM_PLATFORM"));
    }

    private static void reset(IdentityLab lab, Browser browser, IdentityLab.Child app,
                              TestMailbox mail, JdbcTemplate db) throws Exception {
        String factor = "SELECT totp FROM identity.account WHERE super_admin";
        byte[] before = db.queryForObject(factor, byte[].class);
        assertEquals(202, browser.post(app, "/auth/platform/forgot", Map.of("email", ROOT)).statusCode());
        var reset = mail.take();
        assertEquals("RESET", reset.purpose());
        String fresh = UUID.randomUUID().toString();
        assertEquals(200, browser.post(app, "/auth/platform/reset",
                Map.of("token", reset.token(), "password", fresh)).statusCode());
        assertTrue(before != null && Arrays.equals(before, db.queryForObject(factor, byte[].class)));
        var challenge = browser.post(app, AUTH + "password", Map.of("email", ROOT, "password", fresh));
        assertEquals(202, challenge.statusCode());
        lab.assertRedacted(reset.token(), fresh, challenge.body());
    }
}
