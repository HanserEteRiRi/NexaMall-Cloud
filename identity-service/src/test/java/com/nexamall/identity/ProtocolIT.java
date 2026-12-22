package com.nexamall.identity;

import static com.nexamall.identity.AccountsIT.ADDRESS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.util.JSONObjectUtils;
import com.nimbusds.jwt.SignedJWT;
import org.junit.jupiter.api.Test;

class ProtocolIT {
    private static final String ISSUER = "http://127.0.0.1:9081";

    private static void login(IdentityLab lab, IdentityLab.Child app, Browser browser) throws Exception {
        String password = UUID.randomUUID().toString();
        LoginIT.active(lab, "BUYER", password);
        assertEquals(200, browser.post(app, "/auth/buyer/password",
                Map.of("email", ADDRESS, "password", password)).statusCode());
        lab.assertRedacted(ADDRESS, password, browser.cookie("NM_BUYER"));
    }

    private static JWKSet discover(IdentityLab.Child app) throws Exception {
        var document = app.get("/.well-known/openid-configuration");
        assertEquals(200, document.statusCode());
        var metadata = JSONObjectUtils.parse(document.body());
        assertEquals(ISSUER, metadata.get("issuer"));
        assertEquals(ISSUER + "/oauth2/authorize", metadata.get("authorization_endpoint"));
        assertEquals(ISSUER + "/oauth2/token", metadata.get("token_endpoint"));
        assertEquals(ISSUER + "/oauth2/jwks", metadata.get("jwks_uri"));
        assertEquals(List.of("openid", "buyer.read", "merchant.read", "platform.read",
                "merchant.write", "platform.review"), metadata.get("scopes_supported"));
        var keys = app.get("/oauth2/jwks");
        assertEquals(200, keys.statusCode());
        var jwks = JWKSet.parse(keys.body());
        assertEquals(1, jwks.getKeys().size());
        assertFalse(jwks.getKeys().getFirst().isPrivate());
        return jwks;
    }

    private static void verify(String token, JWKSet jwks, String subject, String sid, String use, String audience,
            String nonce) throws Exception {
        var jwt = SignedJWT.parse(token);
        assertEquals(JWSAlgorithm.RS256, jwt.getHeader().getAlgorithm());
        String kid = jwt.getHeader().getKeyID();
        assertTrue(kid != null && !kid.isBlank());
        assertTrue(jwks.getKeyByKeyId(kid) instanceof RSAKey);
        assertTrue(jwt.verify(new RSASSAVerifier((RSAKey) jwks.getKeyByKeyId(kid))));
        var claims = jwt.getJWTClaimsSet();
        assertTrue(ISSUER.equals(claims.getIssuer()));
        assertTrue(List.of(audience).equals(claims.getAudience()));
        assertTrue(subject.equals(claims.getSubject()));
        assertTrue(sid.equals(claims.getStringClaim("sid")));
        assertTrue(use.equals(claims.getStringClaim("token_use")));
        assertTrue("BUYER".equals(claims.getStringClaim("domain")));
        assertTrue(List.of("pwd").equals(claims.getStringListClaim("amr")));
        assertTrue(Long.valueOf(1).equals(claims.getLongClaim("ver")));
        if (nonce != null) assertTrue(nonce.equals(claims.getStringClaim("nonce")));
        Instant issued = claims.getIssueTime().toInstant();
        Instant expires = claims.getExpirationTime().toInstant();
        Instant now = Instant.now();
        assertTrue(!issued.isAfter(now) && expires.isAfter(now) && !expires.isAfter(issued.plusSeconds(301)));
    }

    private static void refused(HttpResponse<String> response) {
        assertTrue(response.statusCode() == 400 || response.statusCode() == 401);
        assertTrue(response.headers().firstValue("Location").isEmpty());
        assertFalse(response.body().contains("access_token") || response.body().contains("id_token"));
    }

    @Test
    void loopbackCallbackAndOneExchangeYieldTwoDistinctSignedTokens() throws Exception {
        try (var lab = new IdentityLab(); var app = lab.start(); var browser = new Browser()) {
            var keys = discover(app);
            login(lab, app, browser);
            var client = new Oidc("buyer");
            String code = client.authorize(browser, app);
            var result = client.exchange(browser, app, code);
            String access = client.access(result);
            var response = JSONObjectUtils.parse(result.body());
            assertTrue("Bearer".equalsIgnoreCase(JSONObjectUtils.getString(response, "token_type")));
            String id = JSONObjectUtils.getString(response, "id_token");
            assertFalse(access.equals(id));
            var db = lab.db();
            String subject = db.queryForObject("SELECT id::text FROM identity.account WHERE domain='BUYER'", String.class);
            String sid = db.queryForObject("SELECT id::text FROM identity.browser", String.class);
            assertEquals("buyer.read openid", db.queryForObject("SELECT scopes FROM identity.grant_code", String.class));
            verify(access, keys, subject, sid, "access", "buyer-api", null);
            verify(id, keys, subject, sid, "id", "buyer-pc", client.nonce);
            refused(client.exchange(browser, app, code));
            assertEquals(1, db.queryForObject("SELECT count(*) FROM identity.grant_code WHERE redeemed IS NOT NULL "
                    + "AND access_digest IS NOT NULL", Integer.class));
            assertEquals(1, db.queryForObject("SELECT count(*) FROM identity.audit WHERE event='TOKEN'", Integer.class));
            lab.assertRedacted(ADDRESS, browser.cookie("NM_BUYER"), client.state, client.nonce, client.verifier,
                    code, access, id);
        }
    }

    @Test
    void authorizationRequiresExactDomainRedirectScopeAndProof() throws Exception {
        try (var lab = new IdentityLab(); var app = lab.start(); var browser = new Browser()) {
            var client = new Oidc("buyer");
            assertEquals(401, client.request(browser, app).statusCode());
            login(lab, app, browser);
            assertEquals(401, new Oidc("merchant").request(browser, app).statusCode());
            assertEquals(401, new Oidc("platform").request(browser, app).statusCode());
            for (String area : List.of("merchant", "platform")) {
                assertEquals(401, new Oidc(area, true).request(browser, app).statusCode());
            }
            for (var entry : Map.of(
                    "buyer", List.of("openid buyer.read merchant.write", "openid buyer.read platform.review",
                            "openid buyer.read buyer.write"),
                    "merchant", List.of("openid merchant.read platform.review", "openid merchant.write",
                            "merchant.read merchant.write", "openid merchant.read merchant.write merchant.write"),
                    "platform", List.of("openid platform.read merchant.write", "openid platform.review",
                            "platform.read platform.review")).entrySet()) {
                var attempt = new Oidc(entry.getKey());
                for (String scope : entry.getValue()) {
                    var request = attempt.parameters();
                    request.put("scope", scope);
                    var denied = attempt.request(browser, app, request);
                    assertEquals(400, denied.statusCode());
                    refused(denied);
                }
            }
            for (String name : List.of("state", "nonce", "code_challenge", "code_challenge_method")) {
                var fields = client.parameters();
                fields.remove(name);
                refused(client.request(browser, app, fields));
            }
            var invalid = Map.of("redirect_uri", client.callback + "/extra", "client_id", "unknown-pc",
                    "domain", "PLATFORM", "scope", "openid merchant.read", "response_type", "token",
                    "code_challenge_method", "plain", "nonce", "short", "state", "short");
            for (var entry : invalid.entrySet()) {
                var fields = client.parameters();
                fields.put(entry.getKey(), entry.getValue());
                refused(client.request(browser, app, fields));
            }
            assertEquals(0, lab.db().queryForObject("SELECT count(*) FROM identity.grant_code", Integer.class));
        }
    }

    @Test
    void exchangeBindsCodeToClientCallbackAndVerifierAndRequiresSupportedGrant() throws Exception {
        try (var lab = new IdentityLab(); var app = lab.start(); var browser = new Browser()) {
            login(lab, app, browser);
            for (String field : List.of("code_verifier", "client_id", "redirect_uri", "password", "refresh_token", "scope")) {
                var client = new Oidc("buyer");
                String code = client.authorize(browser, app);
                var form = client.form(code);
                var other = new Oidc("merchant");
                switch (field) {
                    case "code_verifier" -> form.put(field, other.verifier);
                    case "client_id" -> {
                        form.put(field, "merchant-pc");
                        form.put("redirect_uri", other.callback);
                    }
                    case "redirect_uri" -> form.put(field, other.callback);
                    case "scope" -> form.put(field, "openid buyer.read merchant.write");
                    default -> form.put("grant_type", field);
                }
                refused(browser.postWithoutCsrf(app, "/oauth2/token", form));
                lab.assertRedacted(code, client.verifier, other.verifier);
            }
            assertEquals(0, lab.db().queryForObject(
                    "SELECT count(*) FROM identity.grant_code WHERE access_digest IS NOT NULL", Integer.class));
        }
    }
}
