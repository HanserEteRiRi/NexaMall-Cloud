package com.nexamall.identity;

import static com.nexamall.identity.AccountsIT.ADDRESS;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.Socket;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import com.nimbusds.jose.util.JSONObjectUtils;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class LostTokenIT {
    private static final String TOKEN = "/oauth2/token";

    @Test
    void committedExchangeSurvivesLostResponseAndRestart() throws Exception {
        try (var lab = new IdentityLab(); var browser = new Browser()) {
            var client = new Oidc("buyer");
            String password = UUID.randomUUID().toString();
            LoginIT.active(lab, "BUYER", password);
            long pid;
            String code;
            String access;
            String id;
            try (var app = lab.start()) {
                pid = app.pid();
                assertEquals(200, browser.post(app, "/auth/buyer/password",
                        Map.of("email", ADDRESS, "password", password)).statusCode());
                code = client.authorize(browser, app);
                var upstream = loseResponse(app.port(), client.form(code));
                access = client.access(upstream);
                id = JSONObjectUtils.getString(JSONObjectUtils.parse(upstream.body()), "id_token");
                assertTrue(access != null && !access.isBlank() && id != null && !id.isBlank());
                assertIssuedOnce(lab.db());
            }
            try (var restarted = lab.start()) {
                assertNotEquals(pid, restarted.pid());
                var replay = restarted.post(TOKEN, client.form(code));
                assertTrue(replay.statusCode() == 400 || replay.statusCode() == 401);
                assertFalse(replay.body().contains("access_token") || replay.body().contains("id_token"));
                assertIssuedOnce(lab.db());
            }
            lab.assertRedacted(ADDRESS, password, browser.cookie("NM_BUYER"), client.state, client.nonce,
                    client.verifier, code, access, id);
            System.out.println("M7-B.6 upstream=200 downstreamBytes=0 restartReplaysDenied=1 tokenAudits=1 digests=1");
        }
    }

    private static void assertIssuedOnce(JdbcTemplate db) {
        assertEquals(1, db.queryForObject("SELECT count(*) FROM identity.audit WHERE event='TOKEN'", Integer.class));
        assertEquals(1, db.queryForObject("SELECT count(access_digest) FROM identity.grant_code", Integer.class));
        assertEquals(1, db.queryForObject("SELECT count(redeemed) FROM identity.grant_code", Integer.class));
    }

    // Only the test observer sees the complete response. The caller receives EOF without HTTP headers.
    private static HttpResponse<String> loseResponse(int port, Map<String, String> form) throws Exception {
        var observed = new CompletableFuture<HttpResponse<String>>();
        var proxy = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 1);
        try (var http = HttpClient.newBuilder().proxy(ProxySelector.of(null)).build()) {
            proxy.createContext(TOKEN, exchange -> {
                try (exchange) {
                    var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + TOKEN))
                            .timeout(Duration.ofSeconds(15))
                            .header("Content-Type", "application/x-www-form-urlencoded")
                            .POST(HttpRequest.BodyPublishers.ofByteArray(exchange.getRequestBody().readAllBytes()))
                            .build();
                    observed.complete(http.send(request, HttpResponse.BodyHandlers.ofString(UTF_8)));
                } catch (Exception failure) {
                    observed.completeExceptionally(new AssertionError("Loopback token exchange failed"));
                }
            });
            proxy.start();
            try (var caller = new Socket()) {
                caller.connect(proxy.getAddress(), 5000);
                caller.setSoTimeout(20000);
                String body = form.entrySet().stream()
                        .map(e -> e.getKey() + "=" + URLEncoder.encode(e.getValue(), UTF_8))
                        .collect(Collectors.joining("&"));
                String request = "POST " + TOKEN + " HTTP/1.1\r\nHost: 127.0.0.1:" + proxy.getAddress().getPort()
                        + "\r\nContent-Type: application/x-www-form-urlencoded\r\nConnection: close\r\nContent-Length: "
                        + body.length() + "\r\n\r\n" + body;
                caller.getOutputStream().write(request.getBytes(UTF_8));
                assertEquals(-1, caller.getInputStream().read());
                return observed.get(5, TimeUnit.SECONDS);
            }
        } finally {
            proxy.stop(0);
        }
    }
}
