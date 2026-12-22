package com.nexamall.gateway;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
final class GatewayIT {
    private static final Pattern READY = Pattern.compile("gateway-ready port=(\\d+)");
    private static final List<String> DOMAINS = List.of("buyer", "merchant", "platform");
    private final HttpClient http = HttpClient.newBuilder().proxy(ProxySelector.of(null))
            .connectTimeout(Duration.ofSeconds(5)).build();
    private final AtomicInteger calls = new AtomicInteger();
    private final StringBuffer logs = new StringBuffer();
    private final List<String> tokens = new ArrayList<>();
    private volatile String expectedBearer;
    private HttpServer identity;
    private RSAKey key;
    private Process gateway;
    private Thread reader;
    private int port;

    @BeforeAll
    void start() throws Exception {
        key = new RSAKeyGenerator(2048).generate();
        identity = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        identity.createContext("/", this::status);
        identity.start();
        var command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xmx160m", "-XX:ActiveProcessorCount=2", "-jar", System.getProperty("gateway.jar")));
        String target = System.getProperty("coverage.target");
        if (target != null) {
            var directory = Files.createDirectories(Path.of(target, "coverage"));
            String id = "gateway-" + UUID.randomUUID();
            command.add(1, "-javaagent:" + Path.of(target, "tools/agent.jar")
                    + "=includes=com.nexamall.*,append=false,sessionid=" + id
                    + ",destfile=" + directory.resolve(id + ".exec"));
        }
        var builder = new ProcessBuilder(command).redirectErrorStream(true);
        var env = builder.environment();
        env.keySet().removeIf(k -> k.startsWith("SPRING_") || k.startsWith("IDENTITY_") || k.startsWith("GATEWAY_"));
        env.put("GATEWAY_PORT", "0");
        env.put("GATEWAY_EXIT_ON_EOF", "true");
        env.put("IDENTITY_PORT", String.valueOf(identity.getAddress().getPort()));
        env.put("IDENTITY_PUBLIC_KEY", Base64.getEncoder().encodeToString(key.toRSAPublicKey().getEncoded()));
        gateway = builder.start();
        var ready = new CompletableFuture<Integer>();
        reader = Thread.startVirtualThread(() -> {
            try (var stream = gateway.inputReader(UTF_8)) {
                String line;
                while ((line = stream.readLine()) != null) {
                    logs.append(line).append('\n');
                    var match = READY.matcher(line);
                    if (match.find()) ready.complete(Integer.parseInt(match.group(1)));
                }
                ready.completeExceptionally(new IOException("Gateway exited before readiness"));
            } catch (IOException failure) {
                ready.completeExceptionally(failure);
            }
        });
        port = ready.get(60, TimeUnit.SECONDS);
    }

    private void status(HttpExchange exchange) throws IOException {
        calls.incrementAndGet();
        try (exchange) {
            for (String domain : DOMAINS) {
                if ("GET".equals(exchange.getRequestMethod())
                        && ("/auth/" + domain + "/resource").equals(exchange.getRequestURI().toString())
                        && expectedBearer != null
                        && List.of(expectedBearer).equals(exchange.getRequestHeaders().get("Authorization"))) {
                    byte[] body = domain.getBytes(UTF_8);
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                    return;
                }
            }
            exchange.sendResponseHeaders(400, -1);
        }
    }

    private JWTClaimsSet.Builder claims(String domain) {
        var now = Instant.now();
        return new JWTClaimsSet.Builder().issuer("http://127.0.0.1:9081").audience(domain + "-api")
                .subject(UUID.randomUUID().toString()).claim("sid", UUID.randomUUID().toString())
                .claim("domain", domain.toUpperCase(Locale.ROOT)).claim("ver", 1).claim("token_use", "access")
                .claim("scope", List.of("openid", domain + ".read"))
                .issueTime(Date.from(now)).expirationTime(Date.from(now.plusSeconds(300)));
    }

    private String sign(JWTClaimsSet.Builder claims) throws Exception {
        var header = new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.computeThumbprint().toString()).build();
        var jwt = new SignedJWT(header, claims.build());
        jwt.sign(new RSASSASigner(key));
        String token = jwt.serialize();
        tokens.add(token);
        return "Bearer " + token;
    }

    private HttpResponse<String> request(String method, String path, String bearer) throws Exception {
        expectedBearer = bearer;
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .method(method, HttpRequest.BodyPublishers.noBody()).timeout(Duration.ofSeconds(10));
        if (bearer != null) request.header("Authorization", bearer);
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString(UTF_8));
    }

    private void denied(int status, String method, String path, String bearer) throws Exception {
        int before = calls.get();
        assertEquals(status, request(method, path, bearer).statusCode(), method + " " + path);
        assertEquals(before, calls.get(), "Rejected request reached identity");
    }

    @Test
    void forwardsEachDomainOnlyToItsOwnStatus() throws Exception {
        for (String domain : DOMAINS) {
            String bearer = sign(claims(domain));
            int before = calls.get();
            var response = request("GET", "/api/" + domain + "/status", bearer);
            assertEquals(200, response.statusCode());
            assertEquals(before + 1, calls.get());
            assertTrue(domain.equals(response.body()), "Unexpected identity response");
            for (String other : DOMAINS) {
                if (!domain.equals(other)) denied(403, "GET", "/api/" + other + "/status", bearer);
            }
        }
    }

    @Test
    void requiresCredentialsAndExactMethod() throws Exception {
        for (String domain : DOMAINS) {
            String path = "/api/" + domain + "/status";
            denied(401, "GET", path, null);
            String bearer = sign(claims(domain));
            for (String method : List.of("POST", "PUT", "PATCH", "DELETE", "HEAD")) {
                denied(404, method, path, bearer);
            }
            denied(404, "GET", path + "/", bearer);
            denied(404, "GET", path + "?buyer=1", bearer);
        }
    }

    @Test
    void rejectsLocalCommandsInternalRoutesAndUnknownTargets() throws Exception {
        String bearer = sign(claims("buyer"));
        for (String path : List.of("/submit", "/query", "/pay", "/refund", "/abandon", "/fault",
                "/actuator/health", "/auth/buyer/resource", "/internal/buyer/status", "/api/buyer/query",
                "/api/unknown/status")) {
            denied(404, "GET", path, bearer);
            denied(404, "POST", path, bearer);
        }
    }

    @AfterAll
    void stop() throws Exception {
        try (http) {
            if (gateway != null) {
                gateway.getOutputStream().close();
                if (!gateway.waitFor(15, TimeUnit.SECONDS)) throw new AssertionError("Gateway did not exit on EOF");
                reader.join();
                assertEquals(0, gateway.exitValue());
                for (String token : tokens) assertFalse(logs.indexOf(token) >= 0, "Token in gateway output");
            }
        } finally {
            if (gateway != null && gateway.isAlive()) gateway.destroyForcibly().waitFor();
            if (identity != null) identity.stop(0);
        }
    }
}
