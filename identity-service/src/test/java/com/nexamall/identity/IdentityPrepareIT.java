package com.nexamall.identity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;

class IdentityPrepareIT {
    @Test
    void oneInvitationOnlyAndNoAdoptionOrOverwriteAfterBinding() throws Exception {
        try (var lab = new IdentityLab(); var mail = new TestMailbox(); var browser = new Browser()) {
            var env = new HashMap<>(lab.preparation());
            env.putAll(mail.options());
            var db = lab.db();
            var buyer = UUID.fromString(env.get("PC_BUYER_ID"));
            var reviewer = UUID.fromString(env.get("PC_REVIEWER_ID"));
            var wrong = new HashMap<>(env);
            wrong.put("SPRING_DATASOURCE_USERNAME", "identity_app");
            assertThrows(IllegalArgumentException.class, () -> IdentityPrepare.run(wrong));
            db.update("""
                    INSERT INTO identity.account(id,domain,delivery_email,status)
                    VALUES (?,'BUYER','orders@example.invalid','PENDING')
                    """, buyer);
            assertThrows(IllegalStateException.class, () -> IdentityPrepare.run(env));
            assertEquals(0, db.queryForObject("SELECT count(*) FROM identity.account WHERE super_admin", Integer.class));
            assertEquals(1, db.update("DELETE FROM identity.account WHERE id=? AND status='PENDING'", buyer));
            assertEquals(0, mail.count());
            IdentityPrepare.run(env);
            var invite = mail.take();
            assertTrue("PLATFORM".equals(invite.domain()) && "INVITE".equals(invite.purpose())
                    && "review@example.invalid".equals(invite.email()));
            assertEquals(1, db.queryForObject("""
                    SELECT count(*) FROM identity.account WHERE id=? AND domain='BUYER' AND status='ACTIVE'
                        AND delivery_email='orders@example.invalid' AND verified_at IS NOT NULL AND credential_version=1
                    """, Integer.class, buyer));
            assertEquals(1, db.queryForObject("""
                    SELECT count(*) FROM identity.account WHERE id=? AND domain='PLATFORM' AND super_admin
                        AND status='AWAITING_BINDING' AND password_hash IS NULL
                    """, Integer.class, reviewer));
            IdentityPrepare.run(env);
            var app = lab.start(mail.options());
            String password = UUID.randomUUID().toString();
            assertEquals(200, browser.post(app, "/auth/platform/accept",
                    Map.of("token", invite.token(), "password", password)).statusCode());
            AdminIT.login(lab, browser, app, Map.of("email", invite.email(), "password", password));
            String factor = "SELECT totp FROM identity.account WHERE id=? AND status='ACTIVE'";
            byte[] before = db.queryForObject(factor, byte[].class, reviewer);
            IdentityPrepare.run(env);
            env.put("PC_BUYER_ID", UUID.randomUUID().toString());
            assertThrows(IllegalStateException.class, () -> IdentityPrepare.run(env));
            assertTrue(before != null && Arrays.equals(before, db.queryForObject(factor, byte[].class, reviewer)));
            assertEquals(1, mail.count());
            assertEquals(2, db.queryForObject("SELECT count(*) FROM identity.account", Integer.class));
            assertEquals(1, db.queryForObject("SELECT count(*) FROM identity.challenge", Integer.class));
            lab.assertRedacted(invite.email(), invite.token(), password, env.get("SPRING_DATASOURCE_PASSWORD"));
        }
    }
}
