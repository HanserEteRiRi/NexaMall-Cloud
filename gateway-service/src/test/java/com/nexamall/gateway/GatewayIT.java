package com.nexamall.gateway;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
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

import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

import com.nexamall.access.ServiceTls;
import com.nexamall.fixtures.TestPki;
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
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
final class GatewayIT {
    private static final Pattern READY = Pattern.compile("gateway-ready port=(\\d+)");
    private static final List<String> DOMAINS = List.of("buyer", "merchant", "platform");
    private static final String BUYER = "/api/buyer/status";
    private final HttpClient http = HttpClient.newBuilder().proxy(ProxySelector.of(null))
            .connectTimeout(Duration.ofSeconds(5)).build();
    private final AtomicInteger calls = new AtomicInteger();
    private final StringBuffer logs = new StringBuffer();
    private final List<String> tokens = new ArrayList<>();
    private volatile String expectedBearer;
    private volatile String upstreamId;
    private volatile List<String> upstreamNames;
    private HttpServer identity, orders, alternate, merchant;
    private static final String MATERIALS="/api/merchant/materials";
    private static final String PROBE="{\"sample\":\"redaction-probe\"}";
    private final AtomicInteger canaryHits=new AtomicInteger();
    private TestPki pki;
    private RSAKey key;
    private Process gateway;
    private Thread reader;
    private int port;
    private volatile String hold;
    private final CompletableFuture<Boolean> entered=new CompletableFuture<>();
    private final CompletableFuture<Boolean> release=new CompletableFuture<>();

    @BeforeAll
    void start(@TempDir Path tlsDir) throws Exception {
        key = new RSAKeyGenerator(2048).generate();
        pki = new TestPki(tlsDir);
        identity = ServiceTls.server(pki.dir("identity"), "identity", "gateway", 0);
        identity.createContext("/", this::status);
        identity.start();
        merchant=ServiceTls.server(pki.dir("merchant"),"merchant","gateway",0);
        merchant.createContext("/",this::merchantRequest);
        merchant.start();
        orders = ServiceTls.server(pki.dir("trade"), "trade", "gateway", 0);
        alternate = ServiceTls.server(pki.dir("trade"),"trade","gateway",0);
        for (var server:List.of(orders,alternate)) {
            server.createContext("/", exchange -> {
                if (server==alternate) canaryHits.incrementAndGet();
                calls.incrementAndGet();
                try (exchange) {
                    if (("/api"+exchange.getRequestURI().getPath().substring("/internal".length())).equals(hold)) {
                        entered.complete(true);
                        release.orTimeout(4,TimeUnit.SECONDS).join();
                    }
                    byte[] path = exchange.getRequestURI().toString().getBytes(UTF_8);
                    exchange.sendResponseHeaders(200, path.length);
                    exchange.getResponseBody().write(path);
                }
            });
        }
        alternate.start();
        orders.start();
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
        env.put("NM_TLS_DIR", pki.dir("gateway").toString());
        env.put("USER_BURST","2");
        env.put("USER_REFILL","1");
        env.put("ORDER_CONCURRENCY","1");
        env.put("ORDER_CANARY","true");
        env.put("ORDER_ALT_PORT",String.valueOf(alternate.getAddress().getPort()));
        env.put("ORDER_PORT", String.valueOf(orders.getAddress().getPort()));
        env.put("IDENTITY_PORT", String.valueOf(identity.getAddress().getPort()));
        env.put("MERCHANT_PORT", String.valueOf(merchant.getAddress().getPort()));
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

    @Test
    void listAndCursorUseTheSameBuyerBoundaryAsDetails() throws Exception {
        String root = "/api/buyer/orders";
        String auth = sign(claims("buyer"));
        for (String suffix : List.of("/", "/before", "/before/", "/before/7", "?buyer=1")) {
            denied(404, "GET", root + suffix, auth);
        }
        for (String path : List.of(root, root + "/before/" + UUID.randomUUID())) {
            denied(404, "POST", path, auth);
            denied(403, "GET", path, sign(claims("merchant")));
            denied(403, "GET", path, sign(claims("buyer").claim("scope", List.of("openid"))));
            denied(403, "GET", path, auth, "Origin", "http://127.0.0.1:9102");
            var response = request("GET", path, auth, "Origin", "http://127.0.0.1:9101");
            assertEquals(200, response.statusCode());
            assertEquals(path.replace("/api/", "/internal/"), response.body());
        }
    }

    @Test
    void onlyGetByPurchaseIdWithBuyerScopeReachesTrade() throws Exception {
        var id = UUID.randomUUID();
        String path = "/api/buyer/orders/" + id;
        String auth = sign(claims("buyer"));
        denied(404,"GET", path + "?buyer=1", auth);
        denied(404,"GET", path + "/", auth);
        denied(404,"GET", "/api/buyer/orders/7", auth);
        denied(404,"POST", path, auth);
        denied(403,"GET", path, sign(claims("merchant")));
        denied(403,"GET", path, sign(claims("buyer").claim("scope",List.of("openid"))));
        var response=request("GET",path,auth);
        assertEquals(200,response.statusCode());
        assertEquals("/internal/buyer/orders/" + id,response.body());
    }

    @Test
    void pcPreflightAndActualOriginAreAreaBound() throws Exception {
        for (String area : DOMAINS) {
            String path="/api/"+area+"/status";
            String origin="http://127.0.0.1:"+(9101+DOMAINS.indexOf(area));
            String other="http://127.0.0.1:"+(9101+(DOMAINS.indexOf(area)+1)%3);
            String method="Access-Control-Request-Method", headers="Access-Control-Request-Headers";
            var result=request("OPTIONS",path,null,"Origin",origin,method,"GET",headers,"authorization");
            assertEquals(204,result.statusCode());
            assertEquals(List.of(origin),result.headers().allValues("Access-Control-Allow-Origin"));
            assertTrue(result.headers().allValues("Access-Control-Allow-Credentials").isEmpty());
            denied(403,"OPTIONS",path,null,"Origin",other,method,"GET",headers,"Authorization");
            denied(403,"OPTIONS",path,null,"Origin",origin,method,"PUT",headers,"Authorization");
            denied(403,"OPTIONS",path,null,"Origin",origin,method,"GET",headers,"Authorization,X-User");
            String token=sign(claims(area));
            denied(403,"GET",path,token,"Origin",other);
            denied(403,"GET",path,token,"Origin",origin,"Origin",origin);
            var response=request("GET",path,token,"Origin",origin);
            assertEquals(200,response.statusCode());
            assertEquals(List.of(origin),response.headers().allValues("Access-Control-Allow-Origin"));
        }
    }

    @Test
    void burstIsPerVerifiedSubjectAndRefills() throws Exception {
        var id=UUID.randomUUID().toString();
        String path="/api/buyer/orders/"+UUID.randomUUID();
        String bearer=sign(claims("buyer").subject(id));
        assertEquals(200,request("GET",path,bearer).statusCode());
        assertEquals(200,request("GET",path,bearer).statusCode());
        denied(429,"GET",path,sign(claims("buyer").subject(id)),"X-Forwarded-For","192.0.2.11");
        assertEquals(200,request("GET",path,sign(claims("buyer"))).statusCode());
        TimeUnit.MILLISECONDS.sleep(1100);
        assertEquals(200,request("GET",path,bearer).statusCode());
    }

    @Test
    void queryConcurrencyIsReleasedAfterResponse() throws Exception {
        hold="/api/buyer/orders/"+UUID.randomUUID();
        var request=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+hold))
                .header("Authorization",sign(claims("buyer"))).GET().build();
        var pending=http.sendAsync(request,HttpResponse.BodyHandlers.discarding());
        String path="/api/buyer/orders/"+UUID.randomUUID();
        try {
            entered.get(4,TimeUnit.SECONDS);
            denied(429,"GET",path,sign(claims("buyer")));
        } finally {
            release.complete(true);
        }
        assertEquals(200,pending.get(5,TimeUnit.SECONDS).statusCode());
        assertEquals(200,request("GET",path,sign(claims("buyer"))).statusCode());
    }

    @Test
    void routingControlsFromOutsideCannotPinAlternate() throws Exception {
        int before=canaryHits.get();
        for (int i=0;i<4;i++) {
            String path="/api/buyer/orders/"+UUID.randomUUID();
            var response=request("GET",path,sign(claims("buyer")),"X-Route-Id","alternate","X-Canary","true");
            assertEquals(200,response.statusCode());
        }
        assertEquals(2,canaryHits.get()-before);
    }

    private void merchantRequest(HttpExchange exchange) throws IOException {
        calls.incrementAndGet();
        try (exchange) {
            var headers=exchange.getRequestHeaders();
            upstreamId=headers.getFirst("X-Request-Id");
            boolean valid=List.of(expectedBearer).equals(headers.get("Authorization"))
                    && !headers.containsKey("X-User-Id") && !headers.containsKey("Cookie");
            if ("POST".equals(exchange.getRequestMethod())) {
                valid=valid && MATERIALS.equals(exchange.getRequestURI().toString())
                        && List.of("submit_1").equals(headers.get("Idempotency-Key"))
                        && List.of("application/json").equals(headers.get("Content-Type"))
                        && PROBE.equals(new String(exchange.getRequestBody().readAllBytes(),UTF_8));
            } else {
                valid=valid && List.of("/api/merchant/categories","/api/platform/reviewer")
                        .contains(exchange.getRequestURI().toString());
            }
            exchange.sendResponseHeaders(valid?204:400,-1);
        }
    }

    @Test
    void merchantAndReviewerReadsRequireTheirOwnScopes() throws Exception {
        String categories="/api/merchant/categories", reviewer="/api/platform/reviewer";
        denied(403,"GET",categories,sign(claims("buyer")));
        denied(403,"GET",reviewer,sign(claims("platform")));
        denied(404,"GET",MATERIALS,sign(claims("merchant")));
        denied(404,"POST",categories,sign(claims("merchant")));
        assertEquals(204,request("GET",categories,sign(claims("merchant"))).statusCode());
        String auth=sign(claims("platform").claim("scope",List.of("openid","platform.read","platform.review")));
        assertEquals(204,request("GET",reviewer,auth).statusCode());
    }

    private HttpResponse<String> submit(String token,HttpRequest.BodyPublisher body,String... headers) throws Exception {
        expectedBearer=token;
        var request=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+MATERIALS))
                .timeout(Duration.ofSeconds(10)).POST(body).header("Authorization",token)
                .header("Content-Type","application/json").header("Idempotency-Key","submit_1")
                .header("X-User-Id","fake").header("X-Request-Id","fake");
        if (headers.length>0) request.headers(headers);
        return http.send(request.build(),HttpResponse.BodyHandlers.ofString(UTF_8));
    }

    @Test
    void onlyBoundedMerchantWritesReachMutualTlsUpstreamWithoutCookies() throws Exception {
        String origin="http://127.0.0.1:9102";
        String method="Access-Control-Request-Method", fields="Access-Control-Request-Headers";
        String allowed="idempotency-key, Authorization, Content-Type";
        assertEquals(204,request("OPTIONS",MATERIALS,null,"Origin",origin,method,"POST",fields,allowed).statusCode());
        denied(403,"OPTIONS",MATERIALS,null,"Origin",origin,method,"POST",fields,allowed+",Cookie");
        denied(403,"OPTIONS",MATERIALS,null,"Origin","http://127.0.0.1:9103",method,"POST",fields,allowed);
        String token=sign(claims("merchant").claim("scope",List.of("openid","merchant.read","merchant.write")));
        int before=calls.get();
        var body=HttpRequest.BodyPublishers.ofString(PROBE);
        assertEquals(403,submit(sign(claims("merchant")),body).statusCode());
        assertEquals(403,submit(sign(claims("buyer")),body).statusCode());
        assertEquals(400,submit(token,body,"Idempotency-Key","second").statusCode());
        assertEquals(400,submit(token,body,"Content-Encoding","gzip").statusCode());
        assertEquals(400,submit(token,HttpRequest.BodyPublishers.ofInputStream(
                ()->new java.io.ByteArrayInputStream(PROBE.getBytes(UTF_8)))).statusCode());
        assertEquals(400,submit(token,HttpRequest.BodyPublishers.ofString("x".repeat(16385))).statusCode());
        assertEquals(before,calls.get());
        var response=submit(token,body,"Origin",origin,"Cookie","session=test");
        assertEquals(204,response.statusCode());
        assertEquals(List.of(origin),response.headers().allValues("Access-Control-Allow-Origin"));
        assertEquals(requestId(response),upstreamId);
        assertEquals(before+1,calls.get());
    }

    private void status(HttpExchange exchange) throws IOException {
        calls.incrementAndGet();
        try (exchange) {
            upstreamNames = exchange.getRequestHeaders().keySet().stream()
                    .map(s -> s.toLowerCase(Locale.ROOT)).toList();
            upstreamId = exchange.getRequestHeaders().getFirst("X-Request-Id");
            for (String domain : DOMAINS) {
                if ("GET".equals(exchange.getRequestMethod())
                        && ("/internal/" + domain + "/status").equals(exchange.getRequestURI().toString())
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

    private void refused(SSLContext context) throws Exception {
        int before = calls.get();
        var uri = URI.create("https://127.0.0.1:" + identity.getAddress().getPort() + "/internal/buyer/status");
        var request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(5)).build();
        try (var client = HttpClient.newBuilder().proxy(ProxySelector.of(null)).sslContext(context).build()) {
            var failure = assertThrows(IOException.class, () -> client.send(request, HttpResponse.BodyHandlers.discarding()));
            assertFalse(failure instanceof HttpTimeoutException, "Expected handshake rejection, not timeout");
            assertEquals(before, calls.get(), "TLS rejection must precede HTTP dispatch");
        }
    }

    @Test
    void rejectsMissingClientCertificateEvenWhenServerIsTrusted() throws Exception {
        var trust = KeyStore.getInstance("PKCS12");
        trust.load(null, null);
        try (var input = Files.newInputStream(pki.dir("gateway").resolve("ca.pem"))) {
            trust.setCertificateEntry("ca", CertificateFactory.getInstance("X.509").generateCertificate(input));
        }
        var factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        factory.init(trust);
        var context = SSLContext.getInstance("TLS");
        context.init(new KeyManager[0], factory.getTrustManagers(), null);
        refused(context);
    }

    @Test
    void rejectsIndependentTrustRoot(@TempDir Path otherDirectory) throws Exception {
        var other = new TestPki(otherDirectory);
        refused(ServiceTls.context(other.dir("gateway"), "gateway", "identity"));
    }

    @Test
    void rejectsWrongCallerAndWrongServerDespiteSharedCaAndLoopbackAddress() throws Exception {
        refused(ServiceTls.context(pki.dir("trade"), "trade", "identity"));
        refused(ServiceTls.context(pki.dir("gateway"), "gateway", "trade"));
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
        return sign(claims, key, JWSAlgorithm.RS256, key.computeThumbprint().toString());
    }

    private String sign(JWTClaimsSet.Builder claims, RSAKey signer, JWSAlgorithm algorithm, String kid) throws Exception {
        var header = new JWSHeader.Builder(algorithm).keyID(kid).build();
        var jwt = new SignedJWT(header, claims.build());
        jwt.sign(new RSASSASigner(signer));
        String token = jwt.serialize();
        tokens.add(token);
        return "Bearer " + token;
    }

    private HttpResponse<String> request(String method, String path, String bearer, String... headers) throws Exception {
        expectedBearer = bearer;
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .method(method, HttpRequest.BodyPublishers.noBody()).timeout(Duration.ofSeconds(10));
        if (bearer != null) request.header("Authorization", bearer);
        if (headers.length > 0) request.headers(headers);
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString(UTF_8));
    }

    private static String requestId(HttpResponse<String> response) {
        var ids = response.headers().allValues("X-Request-Id");
        assertEquals(1, ids.size());
        String id = ids.getFirst();
        assertTrue(id.matches("[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}"), "Expected UUID request ID");
        return id;
    }

    private void denied(int status, String method, String path, String bearer, String... headers) throws Exception {
        int before = calls.get();
        var response = request(method, path, bearer, headers);
        assertEquals(status, response.statusCode(), method + " " + path);
        assertEquals(before, calls.get(), "Rejected request reached identity");
        requestId(response);
        assertTrue(response.headers().firstValue("Cache-Control").orElse("").contains("no-store"));
        String expected = method.equals("HEAD") ? "" : "{\"error\":\"" + HttpStatus.valueOf(status).name() + "\"}";
        assertTrue(expected.equals(response.body()), "Unexpected error body");
    }

    @Test
    void rejectsUntrustedSignaturesAlgorithmsAndKeyIds() throws Exception {
        String kid = key.computeThumbprint().toString();
        denied(401, "GET", BUYER, sign(claims("buyer"), new RSAKeyGenerator(2048).generate(), JWSAlgorithm.RS256, kid));
        denied(401, "GET", BUYER, sign(claims("buyer"), key, JWSAlgorithm.RS512, kid));
        denied(401, "GET", BUYER, sign(claims("buyer"), key, JWSAlgorithm.RS256, "unknown"));
        denied(401, "GET", BUYER, sign(claims("buyer"), key, JWSAlgorithm.RS256, null));
    }

    @Test
    void rejectsInvalidAccessClaimsBeforeCheckingPermissions() throws Exception {
        denied(401, "GET", BUYER, sign(claims("buyer").issuer("http://127.0.0.1:9082")));
        denied(401, "GET", BUYER, sign(claims("buyer").audience("merchant-api")));
        denied(401, "GET", BUYER, sign(claims("buyer").audience(List.of("buyer-api", "merchant-api"))));
        denied(401, "GET", BUYER, sign(claims("buyer").claim("token_use", "id")));
        denied(401, "GET", BUYER, sign(claims("buyer").claim("domain", "UNKNOWN")));
        denied(401, "GET", BUYER, sign(claims("buyer").subject("123")));
        denied(401, "GET", BUYER, sign(claims("buyer").claim("sid", "123")));
        denied(401, "GET", BUYER, sign(claims("buyer").claim("ver", 0)));
        denied(401, "GET", BUYER, sign(claims("buyer").claim("ver", "1")));
        var now = Instant.now();
        denied(401, "GET", BUYER, sign(claims("buyer").issueTime(Date.from(now.minusSeconds(420)))
                .expirationTime(Date.from(now.minusSeconds(120)))));
        denied(401, "GET", BUYER, sign(claims("buyer").expirationTime(null)));
        denied(403, "GET", BUYER, sign(claims("buyer").claim("scope", List.of("openid"))));
    }

    @Test
    void rejectsDuplicateOrMalformedCredentials() throws Exception {
        String bearer = sign(claims("buyer"));
        denied(401, "GET", BUYER, bearer, "Authorization", bearer);
        denied(401, "GET", BUYER, "Bearer malformed");
        denied(401, "GET", BUYER, "Basic invalid");
    }

    @Test
    void stripsUntrustedHeadersAndGeneratesFreshCorrelation() throws Exception {
        String supplied = UUID.randomUUID().toString();
        var response = request("GET", BUYER, sign(claims("buyer")),
                "X-Request-Id", supplied, "Cookie", "session=redaction-probe", "X-Debug", "true",
                "X-User-Id", "123", "X-Internal-Identity", "gateway", "X-Route-Id", "alternate",
                "X-Forwarded-For", "192.0.2.10", "X-Forwarded-Host", "example.invalid",
                "Forwarded", "for=192.0.2.10", "X-Real-IP", "192.0.2.10", "X-Custom", "probe");
        assertEquals(200, response.statusCode());
        String id = requestId(response);
        assertFalse(id.equals(supplied));
        assertTrue(id.equals(upstreamId), "Missing or mismatched upstream correlation");
        for (String name : upstreamNames) {
            assertFalse(name.equals("cookie") || name.equals("forwarded")
                    || (name.startsWith("x-") && !name.equals("x-request-id")), "Unexpected upstream header " + name);
        }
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
                assertFalse(logs.toString().contains("redaction-probe"), "Cookie in gateway output");
                for (String token : tokens) assertFalse(logs.indexOf(token) >= 0, "Token in gateway output");
            }
        } finally {
            if (gateway != null && gateway.isAlive()) gateway.destroyForcibly().waitFor();
            if (alternate != null) alternate.stop(0);
            if (orders != null) orders.stop(0);
            if (identity != null) identity.stop(0);
            if (merchant != null) merchant.stop(0);
        }
    }
}
