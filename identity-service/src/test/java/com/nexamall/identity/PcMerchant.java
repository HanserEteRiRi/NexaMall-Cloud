package com.nexamall.identity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.nexamall.fixtures.MerchantLab;
import com.nexamall.fixtures.TestPki;
import com.nimbusds.jose.util.JSONObjectUtils;
import com.nimbusds.jwt.SignedJWT;

final class PcMerchant implements AutoCloseable {
    private final MerchantLab db;
    private final EdgeChild service;
    private String reviewer;
    private UUID second;

    PcMerchant(TestPki pki, String publicKey, String grpc, TestMailbox mail) throws Exception {
        db = new MerchantLab();
        try {
            var env = new HashMap<>(db.env());
            env.put("NM_TLS_DIR", pki.dir("merchant").toString());
            env.put("NM_MERCHANT_GRPC_PORT", grpc);
            env.put("IDENTITY_PUBLIC_KEY", publicKey);
            env.put("MERCHANT_PORT", "0");
            env.put("MERCHANT_MAIL_PORT", mail.options().get("IDENTITY_MAIL_PORT"));
            service = new EdgeChild("merchant", env);
        } catch (Exception | Error failure) {
            db.close();
            throw failure;
        }
    }

    String port() {
        return Integer.toString(service.port());
    }

    void stageReviewers(IdentityLab lab) {
        // Only the bootstrap identity and the single, newly invited fixture subject.
        var primary = lab.db().queryForObject(
                "SELECT id FROM identity.account WHERE domain='PLATFORM' AND super_admin", UUID.class);
        db.db().update("INSERT INTO merchant.reviewer(subject) VALUES (?)", primary);
    }

    void secondReviewer(IdentityLab lab) {
        if (second != null) throw new IllegalStateException();
        second = lab.db().queryForObject(
                "SELECT id FROM identity.account WHERE domain='PLATFORM' AND NOT super_admin", UUID.class);
        db.db().update("INSERT INTO merchant.reviewer(subject) VALUES (?)", second);
    }

    void assertOperating() {
        var sql = db.db();
        assertEquals(2, sql.queryForObject("SELECT count(*) FROM merchant.reviewer", Integer.class));
        assertEquals(List.of("PAUSE", "FREEZE_BUSINESS", "FREEZE_RISK", "UNFREEZE"), sql.queryForList(
                "SELECT action FROM merchant.shop_audit ORDER BY version", String.class));
        assertEquals(List.of("Sample A:PAUSED:NONE:5", "Sample C:OPEN:NONE:1"), sql.queryForList(
                "SELECT name||':'||intent||':'||restriction||':'||version FROM merchant.shop WHERE NOT closed ORDER BY name",
                String.class));
        System.out.println("pc count operating-audits=4");
        System.out.println("pc count reviewers=2");
    }

    void reviewer(IdentityLab identity, IdentityLab.Child app, TestMailbox mail, String address,
                  List<String> secrets) throws Exception {
        try (var admin = new Browser()) {
            String invite = mail.take().token();
            String password = Login.random();
            assertEquals(200, admin.post(app, "/auth/platform/accept",
                    Map.of("token", invite, "password", password)).statusCode());
            AdminIT.login(identity, admin, app, Map.of("email", address, "password", password));
            var pc = new Oidc("platform", true);
            String code = pc.authorize(admin, app);
            reviewer = pc.access(pc.exchange(admin, app, code));
            secrets.addAll(List.of(invite, password, code, pc.verifier, reviewer));
            db.db().update("INSERT INTO merchant.reviewer(subject) VALUES (?)",
                    UUID.fromString(SignedJWT.parse(reviewer).getJWTClaimsSet().getSubject()));
        }
    }

    void decide(boolean approve) throws Exception {
        String port = System.getenv().getOrDefault("PC_GATEWAY_PORT", "9080");
        String base = "http://127.0.0.1:" + port + "/api/platform/applications/";
        try (var http = HttpClient.newBuilder().proxy(ProxySelector.of(null)).build()) {
            var list = HttpRequest.newBuilder(URI.create(base + "page/0")).timeout(Duration.ofSeconds(10))
                    .header("Authorization", "Bearer " + reviewer).GET().build();
            var response = http.send(list, HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode());
            var items = tools.jackson.databind.json.JsonMapper.builder().build().readTree(response.body());
            assertEquals(1, items.size());
            var item = items.get(0);
            String id = UUID.fromString(item.get("id").asString()).toString();
            var payload = Map.<String, Object>of("version", item.get("version").asInt(),
                    "decision", approve ? "APPROVED" : "REJECTED", "reason", approve ? "" : "Revise proof");
            var action = HttpRequest.newBuilder(URI.create(base + id + "/decision")).timeout(Duration.ofSeconds(10))
                    .header("Authorization", "Bearer " + reviewer).header("Content-Type", "application/json")
                    .header("Idempotency-Key", UUID.randomUUID().toString())
                    .POST(HttpRequest.BodyPublishers.ofString(JSONObjectUtils.toJSONString(new HashMap<>(payload)))).build();
            assertEquals(200, http.send(action, HttpResponse.BodyHandlers.discarding()).statusCode());
        }
    }

    void assertInvitations() {
        var sql = db.db();
        assertEquals(List.of("ACCEPTED:4","REVOKED:4"),sql.queryForList(
                "SELECT status||':'||count(*) FROM merchant.invitation GROUP BY status ORDER BY status",String.class));
        assertEquals(List.of("1:false","1:true","2:true"),sql.queryForList("""
                SELECT generation||':'||(ended_at IS NULL)::text FROM merchant.employment ORDER BY 1
                """,String.class));
        assertEquals(List.of("Sample A:Observer:2", "Sample C:READER:1"),sql.queryForList("""
                SELECT s.name||':'||r.name||':'||e.generation FROM merchant.shop_grant g
                JOIN merchant.employment e ON e.id=g.employment_id
                JOIN merchant.shop s ON s.id=g.shop_id JOIN merchant.staff_role r ON r.id=g.role_id
                WHERE g.revoked_at IS NULL ORDER BY 1
                """,String.class));
        assertEquals(List.of("VIEW","VIEW"),sql.queryForList("SELECT action FROM merchant.active_action",String.class));
        assertEquals(3,sql.queryForObject("SELECT count(*) FROM merchant.shop_grant WHERE revoked_at IS NOT NULL",Integer.class));
        assertEquals(2,sql.queryForObject("SELECT count(*) FROM merchant.shop_audit",Integer.class));
        assertEquals(List.of("Sample A:OPEN:1","Sample A:OPEN:3","Sample C:OPEN:1"),sql.queryForList(
                "SELECT name||':'||intent||':'||version FROM merchant.shop ORDER BY 1", String.class));
        System.out.println("pc count accepted-offers=4");
        System.out.println("pc count revoked-offers=4");
        System.out.println("pc count retained-readers=2");
    }

    void assertTeam() {
        var sql = db.db();
        assertEquals(2, sql.queryForObject("SELECT count(*) FROM merchant.decision WHERE decision='APPROVED'", Integer.class));
        assertEquals(List.of("Sample A:OPEN:1", "Sample A:OPEN:3"), sql.queryForList(
                "SELECT name||':'||intent||':'||version FROM merchant.shop ORDER BY version", String.class));
        assertEquals(List.of("Control:2:true", "Observer:1:true", "Spare:2:false"), sql.queryForList("""
                SELECT r.name||':'||r.version||':'||v.enabled::text FROM merchant.staff_role r
                JOIN merchant.role_revision v ON (v.role_id,v.version)=(r.id,r.version)
                WHERE NOT r.template ORDER BY r.name
                """, String.class));
        assertTrue(sql.queryForObject("""
                SELECT count(*)=1 FROM merchant.employment e
                JOIN merchant.proprietor p ON p.subject=e.subject AND p.business_id<>e.business_id
                WHERE ended_at IS NULL
                """, Boolean.class));
        assertEquals(List.of("PAUSE", "RESUME", "VIEW", "VIEW"), sql.queryForList(
                "SELECT action FROM merchant.active_action ORDER BY action", String.class));
        assertEquals(2, sql.queryForObject("SELECT count(*) FROM merchant.shop_grant WHERE revoked_at IS NULL", Integer.class));
        assertEquals(List.of("PAUSE:Control", "RESUME:Control"), sql.queryForList("""
                SELECT a.action||':'||r.name FROM merchant.staff_audit a JOIN merchant.staff_role r ON r.id=a.role_id
                JOIN merchant.shop s ON s.id=a.shop_id AND s.business_id=a.business_id
                WHERE a.action IN ('PAUSE','RESUME') AND a.version=2 ORDER BY a.action
                """, String.class));
        System.out.println("pc count dual-stores=2");
        System.out.println("pc count role-sources=2");
        System.out.println("pc count operating-sources=2");
    }

    void assertApplications(boolean review) {
        var sql = db.db();
        assertEquals(List.of("REJECTED", "APPROVED", "APPROVED"), sql.queryForList(
                "SELECT status FROM merchant.application WHERE legal_name='Sample Studio' ORDER BY version", String.class));
        assertEquals(review ? 4 : 3, sql.queryForObject("SELECT count(*) FROM merchant.decision", Integer.class));
        assertEquals(review ? 4 : 3, sql.queryForObject("SELECT count(*) FROM merchant.notification", Integer.class));
        assertEquals(review ? 4 : 3, sql.queryForObject("SELECT count(*) FROM merchant.application_material", Integer.class));
        assertEquals(review ? 3 : 2, sql.queryForObject("SELECT count(*) FROM merchant.entitlement", Integer.class));
        assertTrue(sql.queryForObject("SELECT count(*)=2 AND count(DISTINCT business_id)=1 FROM merchant.shop", Boolean.class));
        if (review) {
            assertEquals(1, sql.queryForObject("""
                    SELECT count(*) FROM merchant.application WHERE legal_name='Sample Twin'
                        AND status='APPROVED' AND version=1
                    """, Integer.class));
        }
        System.out.println("pc count applications=" + (review ? 4 : 3));
        System.out.println("pc count notices=" + (review ? 4 : 3));
        System.out.println("pc count opened=2");
    }

    @Override
    public void close() throws Exception {
        try (db; service) {
            service.assertRedacted("SYNTHETIC-");
        }
    }
}
