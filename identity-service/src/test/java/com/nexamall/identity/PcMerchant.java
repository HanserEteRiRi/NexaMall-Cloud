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

    void assertApplications() {
        var sql = db.db();
        assertEquals(List.of("REJECTED", "APPROVED", "APPROVED"), sql.queryForList(
                "SELECT status FROM merchant.application ORDER BY version", String.class));
        assertEquals(3, sql.queryForObject("SELECT count(*) FROM merchant.decision", Integer.class));
        assertEquals(3, sql.queryForObject("SELECT count(*) FROM merchant.notification", Integer.class));
        assertEquals(3, sql.queryForObject("SELECT count(*) FROM merchant.application_material", Integer.class));
        assertEquals(2, sql.queryForObject("SELECT count(*) FROM merchant.entitlement", Integer.class));
        assertTrue(sql.queryForObject("SELECT count(*)=2 AND count(DISTINCT business_id)=1 FROM merchant.shop", Boolean.class));
        System.out.println("pc count applications=3");
        System.out.println("pc count notices=3");
        System.out.println("pc count opened=2");
    }

    @Override
    public void close() throws Exception {
        try (db; service) {
            service.assertRedacted("SYNTHETIC-");
        }
    }
}
