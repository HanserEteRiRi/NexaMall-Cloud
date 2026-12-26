package com.nexamall.identity;

import static com.nexamall.identity.MerchantScene.M;
import static com.nexamall.identity.StaffScene.*;
import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.nimbusds.jose.util.JSONObjectUtils;
import com.nimbusds.jwt.SignedJWT;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class StaffAccessIT {
    private static final String NEW = "new.staff+one@example.invalid";
    private static final String EXISTING = "known.staff@example.invalid";

    @Test
    void verifiedRecipientAndCurrentInvitationAreBothRequired(@TempDir Path dir) throws Exception {
        try (var s = new MerchantScene(dir)) {
            var f = new StaffScene(s);
            var known = f.register(EXISTING);
            String original = account(s, EXISTING);
            var alpha = List.of(grant(f.a, f.reader, 1));
            var delayed = f.invite(s.merchant, "New.Staff+One@example.invalid", alpha);
            assertEquals(0, s.accounts.db().queryForObject("""
                    SELECT count(*) FROM identity.account WHERE domain='MERCHANT' AND lower(delivery_email)=?
                    """, Integer.class, NEW));
            f.accept(known.first(), delayed, "wrong-recipient", 404);
            var fresh = f.register(NEW, delayed);
            s.get(fresh.first(), M + "shops/" + f.a, 404);
            var replacement = f.delivered(NEW, s.call(s.merchant, M + "invitations/" + delayed.id() + "/resend",
                    "resend", Map.of("version", 1), 200), 2);
            f.accept(fresh.first(), delayed, "late", 404);
            f.accept(known.second(), replacement, "wrong-again", 404);

            var charlie = List.of(grant(f.c, f.reader, 1));
            var cancelled = f.invite(s.merchant, EXISTING, charlie);
            s.call(s.merchant, M + "invitations/" + cancelled.id() + "/cancel", "cancel", Map.of("version", 1), 200);
            f.accept(known.first(), cancelled, "revoked", 409);
            var expired = f.invite(s.merchant, EXISTING, charlie);
            assertEquals(1, s.lab.db().update("""
                    UPDATE merchant.invitation SET expires_at=clock_timestamp()-interval '1 second' WHERE id=?::uuid
                    """, expired.id()));
            f.accept(known.first(), expired, "expired", 409);
            var valid = f.invite(s.merchant, EXISTING, charlie);
            s.get(known.second(), M + "shops/" + f.c, 404);
            counts(s, 0);

            join(s, f, fresh, replacement, f.a, f.c);
            counts(s, 1);
            join(s, f, known, valid, f.c, f.a);
            counts(s, 2);
            var page = invitations(s, s.merchant, f.c);
            assertEquals(3, page.size());
            checkOffer(page.get(0), valid, "ACCEPTED", 2, false, false);
            checkOffer(page.get(1), cancelled, "REVOKED", 2, false, false);
            checkOffer(page.get(2), expired, "EXPIRED", 1, true, true);
            assertEquals("k***", page.get(2).get("recipient").asString());
            assertEquals("[]", s.get(s.merchant, M + "shops/" + f.c + "/invitations/page/1", 200));
            s.get(known.second(), M + "shops/" + f.c + "/invitations/page/0", 403);
            s.get(known.second(), M + "shops/" + f.a + "/invitations/page/0", 404);
            var renewed = f.delivered(EXISTING, s.call(s.merchant, M + "invitations/" + expired.id() + "/resend",
                    "expired-resend", Map.of("version", 1), 200), 2);
            checkOffer(invitations(s, s.merchant, f.c).get(0), renewed, "PENDING", 2, true, true);
            assertTrue(original.equals(account(s, EXISTING)), "Existing account or password changed");
            assertEquals(2, s.accounts.db().queryForObject("""
                    SELECT count(*) FROM identity.account WHERE domain='MERCHANT' AND delivery_email IN (?,?)
                    """, Integer.class, EXISTING, NEW));
            System.out.println("M7-E access new=1 existing=1 devices=4 wrongRecipient=2 late=1"
                    + " revoked=1 expired=1 accept=2 sameKey=2 otherKeyConflicts=2 employments=2 grants=2");
        }
    }

    private static JsonNode invitations(MerchantScene s, String token, String shop) throws Exception {
        String reply = s.get(token, M + "shops/" + shop + "/invitations/page/0", 200);
        assertFalse(reply.contains("@") || reply.contains("digest") || reply.contains("token"));
        return JsonMapper.builder().build().readTree(reply);
    }

    private static void checkOffer(JsonNode item, Invitation expected, String status, int version,
                                   boolean cancel, boolean resend) {
        assertEquals(9, item.size());
        assertEquals(expected.id(), item.get("id").asString());
        assertEquals(status, item.get("status").asString());
        assertEquals(version, item.get("version").asInt());
        assertEquals(cancel, item.get("canCancel").asBoolean());
        assertEquals(resend, item.get("canResend").asBoolean());
        Instant.parse(item.get("expiresAt").asString());
        UUID.fromString(item.get("business").asString());
        assertFalse(item.toString().contains(expected.token()));
    }

    @Test
    void delegateHistoryRequiresCurrentStintAndEveryTarget(@TempDir Path dir) throws Exception {
        try (var s = new MerchantScene(dir)) {
            var f = new StaffScene(s);
            var staff = f.register(EXISTING);
            var admin = List.of(grant(f.a, f.admin, 1), grant(f.c, f.admin, 1));
            var hired = f.invite(s.merchant, EXISTING, admin);
            String member = id(f.accept(staff.first(), hired, "hire", 200));
            var both = f.invite(staff.first(), NEW, List.of(grant(f.a, f.reader, 1), grant(f.c, f.reader, 1)));
            var sent = invitations(s, staff.second(), f.a);
            assertEquals(1, sent.size());
            assertEquals(sent, invitations(s, staff.first(), f.c));
            checkOffer(sent.get(0), both, "PENDING", 1, true, true);
            var grants = sent.get(0).get("grants");
            assertEquals(2, grants.size());
            for (var grant : grants) {
                assertEquals(6, grant.size());
                assertEquals(f.reader, grant.get("role").asString());
                assertEquals("READER", grant.get("roleName").asString());
                assertEquals(1, grant.get("version").asInt());
                assertTrue(grant.get("template").asBoolean());
                assertEquals(grant.get("shop").asString().equals(f.a) ? "Alpha" : "Charlie",
                        grant.get("shopName").asString());
            }
            checkOffer(invitations(s, s.merchant, f.a).get(0), both, "PENDING", 1, true, false);
            String custom = id(s.call(s.merchant, M + "roles", "custom",
                    Map.of("name", "Limited", "actions", List.of("VIEW")), 200));
            var target = List.of(grant(f.a, custom, 1));
            var delegated = f.invite(staff.first(), NEW, target);
            var direct = f.invite(s.merchant, NEW, target);
            checkOffer(invitations(s, staff.second(), f.a).get(0), delegated, "PENDING", 1, true, true);
            s.call(s.merchant, M + "roles/" + custom, "edit",
                    Map.of("version", 1, "enabled", true, "actions", List.of("VIEW", "PAUSE")), 200);
            assertEquals(sent, invitations(s, staff.first(), f.a));
            checkOffer(invitations(s, s.merchant, f.a).get(0), direct, "PENDING", 1, true, false);

            String command = M + "staff/" + member + "/";
            s.call(s.merchant, command + "remove", "remove", grant(f.c, f.admin, 1), 200);
            assertEquals(0, invitations(s, staff.second(), f.a).size());
            s.call(s.merchant, command + "leave", "leave", Map.of("generation", 1), 200);
            f.accept(staff.first(), f.invite(s.merchant, EXISTING, admin), "rehire", 200);
            assertEquals(0, invitations(s, staff.first(), f.a).size());
        }
    }

    private static String account(MerchantScene s, String email) {
        return s.accounts.db().queryForObject("""
                SELECT id::text||':'||password_hash FROM identity.account WHERE domain='MERCHANT' AND delivery_email=?
                AND status='ACTIVE' AND credential_version=1 AND verified_at IS NOT NULL
                """, String.class, email);
    }

    private static void join(MerchantScene s, StaffScene f, Staff staff, Invitation invitation,
                             String allowed, String forbidden) throws Exception {
        String reply = f.accept(staff.first(), invitation, "join", 200);
        assertEquals(1, ((Number) JSONObjectUtils.parse(reply).get("generation")).intValue());
        assertTrue(reply.equals(f.accept(staff.second(), invitation, "join", 200)));
        f.accept(staff.first(), invitation, "join-again", 409);
        UUID subject = UUID.fromString(SignedJWT.parse(staff.first()).getJWTClaimsSet().getSubject());
        assertEquals(1, s.lab.db().queryForObject("""
                SELECT count(*) FROM merchant.employment e JOIN merchant.invitation i ON i.accepted_by=e.id
                JOIN merchant.shop_grant g ON g.employment_id=e.id AND g.invitation_id=i.id
                WHERE e.id=?::uuid AND e.subject=? AND e.generation=1 AND i.id=?::uuid AND i.status='ACCEPTED'
                AND g.shop_id=?::uuid AND g.role_id=?::uuid AND g.granted_version=1
                """, Integer.class, id(reply), subject, invitation.id(), allowed, f.reader));
        for (var token : List.of(staff.first(), staff.second())) {
            assertEquals(allowed, id(s.get(token, M + "shops/" + allowed, 200)));
            s.get(token, M + "shops/" + forbidden, 404);
        }
    }

    private static void counts(MerchantScene s, int expected) {
        var db = s.lab.db();
        assertEquals(expected, db.queryForObject("SELECT count(*) FROM merchant.employment", Integer.class));
        assertEquals(expected, db.queryForObject("SELECT count(*) FROM merchant.shop_grant", Integer.class));
        for (var action : List.of("ACCEPT", "GRANT")) {
            assertEquals(expected, db.queryForObject(
                    "SELECT count(*) FROM merchant.staff_audit WHERE action=?", Integer.class, action));
        }
    }
}
