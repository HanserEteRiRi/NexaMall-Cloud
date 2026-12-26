package com.nexamall.identity;

import static com.nexamall.identity.MerchantScene.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.*;

import com.nimbusds.jose.util.JSONObjectUtils;
import com.nimbusds.jwt.SignedJWT;
import tools.jackson.databind.json.JsonMapper;

/** Real owner, reviewer and two storefronts. MerchantScene owns all processes and browser lifetimes. */
final class StaffScene {
    private final MerchantScene s;
    final String a;
    final String c;
    final String reader;
    final String operator;
    final String admin;

    StaffScene(MerchantScene scene) throws Exception {
        s = scene;
        s.authorize(s.reviewer);
        onboard(s.merchant);
        a = open(s.merchant, "Alpha");
        c = open(s.merchant, "Charlie");
        var roles = templates(s.merchant);
        reader = roles.get("READER");
        operator = roles.get("OPERATOR");
        admin = roles.get("ADMIN");
    }

    static String id(String result) throws Exception {
        return UUID.fromString((String) JSONObjectUtils.parse(result).get("id")).toString();
    }

    void onboard(String owner) throws Exception {
        String proof = id(s.call(owner, M + "materials", "proof", material("digital"), 200));
        String application = id(s.call(owner, M + "applications", "apply", Map.of(
                "legalName", "SYNTHETIC-company-" + proof, "contact", "SYNTHETIC-owner",
                "materials", List.of(proof), "categories", List.of("DIGITAL")), 200));
        s.call(s.reviewer, P + "applications/" + application + "/decision", application,
                Map.of("version", 1, "decision", "APPROVED", "reason", ""), 200);
    }

    String open(String owner, String name) throws Exception {
        return id(s.call(owner, M + "shops", "open-" + name,
                Map.of("name", name, "categories", List.of("DIGITAL")), 200));
    }

    Map<String,String> templates(String owner) throws Exception {
        var roles = new HashMap<String,String>();
        var page = JsonMapper.builder().build().readTree(s.get(owner, M + "roles/page/0", 200));
        for (var role : page) {
            if (role.get("template").asBoolean()) {
                roles.put(role.get("name").asString(), UUID.fromString(role.get("id").asString()).toString());
            }
        }
        assertEquals(Set.of("READER", "OPERATOR", "ADMIN"), roles.keySet());
        return roles;
    }

    record Staff(Browser one, Browser two, String first, String second) {
        @Override public String toString() { return "[staff devices]"; }
    }

    Staff register(String email) throws Exception {
        return register(email, null);
    }

    Staff register(String email, Invitation invitation) throws Exception {
        s.redact(email);
        assertEquals(202, s.identity.post("/merchant/register", Map.of("email", email)).statusCode());
        var verification = s.mail.take();
        String password = Login.random();
        s.redact(verification.token(), password);
        assertEquals("MERCHANT", verification.domain());
        assertEquals("ACTIVATE", verification.purpose());
        assertTrue(email.equalsIgnoreCase(verification.email()));
        if (invitation != null) {
            assertEquals(400, s.identity.post("/merchant/activate",
                    Map.of("token", invitation.token(), "password", password)).statusCode());
            assertEquals(1, s.accounts.db().queryForObject("""
                    SELECT count(*) FROM identity.account WHERE domain='MERCHANT' AND delivery_email=?
                    AND status='PENDING' AND verified_at IS NULL AND password_hash IS NULL
                    """, Integer.class, email));
        }
        assertEquals(200, s.identity.post("/merchant/activate",
                Map.of("token", verification.token(), "password", password)).statusCode());
        var one = s.device(email, password);
        var two = s.device(email, password);
        String first = s.grant(one, "merchant", true);
        String second = s.grant(two, "merchant", true);
        var primary = SignedJWT.parse(first).getJWTClaimsSet();
        var secondary = SignedJWT.parse(second).getJWTClaimsSet();
        assertTrue(primary.getSubject().equals(secondary.getSubject()));
        assertFalse(one.cookie("NM_MERCHANT").equals(two.cookie("NM_MERCHANT")));
        return new Staff(one, two, first, second);
    }

    static Map<String,Object> grant(String shop, String role, int version) {
        return Map.of("shop", shop, "role", role, "version", version);
    }

    record Invitation(String id, String token) {
        String path() { return M + "invitations/" + id + "/accept"; }
        Map<String,String> body() { return Map.of("token", token); }
        @Override public String toString() { return "[staff invitation]"; }
    }

    Invitation invite(String sender, String email, List<Map<String,Object>> grants) throws Exception {
        s.redact(email);
        String result = s.call(sender, M + "invitations", UUID.randomUUID().toString(),
                Map.of("email", email, "grants", grants), 200);
        return delivered(email, result, 1);
    }

    Invitation delivered(String email, String result, int version) throws Exception {
        var message = s.mail.take();
        s.redact(message.email(), message.token());
        assertEquals("MERCHANT", message.domain());
        assertEquals("STAFF", message.purpose());
        assertTrue(email.equalsIgnoreCase(message.email()));
        assertFalse(result.contains(message.token()) || result.contains(message.email()));
        var fields = JSONObjectUtils.parse(result);
        assertEquals("PENDING", fields.get("status"));
        assertEquals(version, ((Number) fields.get("version")).intValue());
        String id = id(result);
        assertTrue(message.token().startsWith(id + "."));
        return new Invitation(id, message.token());
    }

    String accept(String staff, Invitation invitation, String key, int status) throws Exception {
        String result = s.call(staff, invitation.path(), key, invitation.body(), status);
        assertFalse(result.contains(invitation.token()));
        return result;
    }
}
