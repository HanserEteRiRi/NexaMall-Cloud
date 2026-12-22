package com.nexamall.identity;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.text.ParseException;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import com.nimbusds.jose.util.JSONObjectUtils;
import com.sun.net.httpserver.HttpServer;

// One client authorization attempt. Keep verifier, state and nonce local to this attempt.
final class Oidc {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder URL = Base64.getUrlEncoder().withoutPadding();
    final String nonce = random();
    final String state = random();
    final String verifier = random();
    final String callback;
    private final String area;

    private final String scopes;

    Oidc(String area) {
        this(area, false);
    }

    Oidc(String area, boolean write) {
        this.area = area;
        scopes = "openid " + area + ".read" + (write ? switch (area) {
            case "merchant" -> " merchant.write";
            case "platform" -> " platform.review";
            default -> throw new IllegalArgumentException("No write scope");
        } : "");
        int port = switch (area) {
            case "buyer" -> 9101;
            case "merchant" -> 9102;
            case "platform" -> 9103;
            default -> throw new IllegalArgumentException("Unknown PC client");
        };
        callback = "http://127.0.0.1:" + port + "/callback";
    }

    private static String random() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return URL.encodeToString(bytes);
    }

    private String challenge() {
        try {
            return URL.encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(UTF_8)));
        } catch (NoSuchAlgorithmException failure) {
            throw new AssertionError(failure);
        }
    }

    Map<String, String> parameters() {
        return new HashMap<>(Map.of("client_id", area + "-pc", "response_type", "code", "redirect_uri", callback,
                "scope", scopes, "state", state, "nonce", nonce,
                "code_challenge", challenge(), "code_challenge_method", "S256"));
    }

    HttpResponse<String> request(Browser browser, IdentityLab.Child app) throws IOException, InterruptedException {
        return request(browser, app, parameters());
    }

    HttpResponse<String> request(Browser browser, IdentityLab.Child app, Map<String, String> fields)
            throws IOException, InterruptedException {
        String query = fields.entrySet().stream().map(e -> e.getKey() + "=" + URLEncoder.encode(e.getValue(), UTF_8))
                .collect(Collectors.joining("&"));
        return browser.get(app, "/oauth2/authorize?" + query);
    }

    String authorize(Browser browser, IdentityLab.Child app) throws Exception {
        var response = request(browser, app);
        assertEquals(302, response.statusCode());
        String location = response.headers().firstValue("Location").orElseThrow();
        assertTrue(location.startsWith(callback + "?") && !location.contains("#"), "Unexpected redirect");
        return receive(URI.create(location), state);
    }

    // Use a separate transport so identity cookies never reach the public client's port.
    private static synchronized String receive(URI location, String expectedState) throws Exception {
        var code = new CompletableFuture<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", location.getPort()), 0);
        try {
            server.createContext("/callback", exchange -> {
                try (exchange) {
                    var uri = exchange.getRequestURI();
                    var values = new HashMap<String, String>();
                    if ("GET".equals(exchange.getRequestMethod()) && "/callback".equals(uri.getRawPath())
                            && uri.getRawQuery() != null) {
                        for (String field : uri.getRawQuery().split("&")) {
                            String[] pair = field.split("=", 2);
                            if (pair.length != 2 || values.putIfAbsent(URLDecoder.decode(pair[0], UTF_8),
                                    URLDecoder.decode(pair[1], UTF_8)) != null) {
                                exchange.sendResponseHeaders(400, -1);
                                return;
                            }
                        }
                    }
                    boolean accepted = expectedState.equals(values.get("state")) && !values.containsKey("error")
                            && !values.getOrDefault("code", "").isBlank() && code.complete(values.get("code"));
                    exchange.sendResponseHeaders(accepted ? 204 : 400, -1);
                }
            });
            server.start();
            try (var client = HttpClient.newBuilder().proxy(ProxySelector.of(null)).build()) {
                var get = HttpRequest.newBuilder(location).timeout(Duration.ofSeconds(5)).GET().build();
                assertEquals(204, client.send(get, HttpResponse.BodyHandlers.discarding()).statusCode());
                return code.get(5, TimeUnit.SECONDS);
            }
        } finally {
            server.stop(0);
        }
    }

    Map<String, String> form(String code) {
        return new HashMap<>(Map.of("grant_type", "authorization_code", "client_id", area + "-pc",
                "redirect_uri", callback, "code_verifier", verifier, "code", code));
    }

    HttpResponse<String> exchange(Browser browser, IdentityLab.Child app, String code)
            throws IOException, InterruptedException {
        return browser.postWithoutCsrf(app, "/oauth2/token", form(code));
    }

    String access(HttpResponse<String> response) {
        assertEquals(200, response.statusCode());
        try {
            var tokens = JSONObjectUtils.parse(response.body());
            assertTrue(!tokens.containsKey("refresh_token") && tokens.containsKey("id_token"));
            return JSONObjectUtils.getString(tokens, "access_token");
        } catch (ParseException failure) {
            throw new AssertionError("Malformed token response");
        }
    }
}
