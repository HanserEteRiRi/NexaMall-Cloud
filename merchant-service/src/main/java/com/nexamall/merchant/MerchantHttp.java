package com.nexamall.merchant;

import static com.nexamall.merchant.Rejected.require;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;

import com.nexamall.access.*;
import com.sun.net.httpserver.*;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;

@Component
@ConditionalOnProperty(name="nm.tls.dir")
final class MerchantHttp implements AutoCloseable {
    private static final int MAX_BODY = 16384;
    private final HttpsServer server;
    private final ExecutorService threads = Executors.newFixedThreadPool(6);
    private final NimbusJwtDecoder decoder;
    private final MerchantOnline online;
    private final MerchantService service;
    private final Acceptance acceptance;

    MerchantHttp(MerchantService service, Acceptance acceptance) throws Exception {
        this.acceptance = acceptance;
        this.service = service;
        var key = AccessPolicy.trustedKey();
        decoder = NimbusJwtDecoder.withPublicKey(key).build();
        decoder.setJwtValidator(new AccessPolicy(key));
        var dir = Path.of(System.getenv("NM_TLS_DIR"));
        online = new MerchantOnline(dir, Integer.parseInt(System.getenv("NM_MERCHANT_GRPC_PORT")));
        server = ServiceTls.server(dir, "merchant", "gateway", Integer.parseInt(System.getenv("MERCHANT_PORT")));
        server.createContext("/", this::handle);
        server.setExecutor(threads);
        server.start();
        LoggerFactory.getLogger(MerchantHttp.class).info("merchant-http-ready port={}", server.getAddress().getPort());
    }

    private static String single(Headers headers, String name) {
        List<String> values = headers.get(name);
        return values != null && values.size() == 1 ? values.getFirst() : "";
    }

    private String dispatch(HttpExchange e, UUID id, MerchantRoute route) throws IOException {
        require(route != null, 404);
        var headers = e.getRequestHeaders();
        String auth = single(headers, "Authorization");
        require(auth.startsWith("Bearer "), 401);
        String raw = auth.substring(7);
        Jwt jwt;
        try {
            jwt = decoder.decode(raw);
        } catch (JwtException | IllegalArgumentException badToken) {
            throw new Rejected(401);
        }
        require(route.permits(jwt), 403);
        String key = single(headers, "Idempotency-Key");
        Map<String,Object> body = Map.of();
        if (route.write()) {
            require(key.matches("[A-Za-z0-9_-]{1,64}") && "application/json".equalsIgnoreCase(single(headers, "Content-Type"))
                    && !headers.containsKey("Content-Encoding"), 400);
            byte[] bytes = e.getRequestBody().readNBytes(MAX_BODY + 1);
            require(bytes.length > 0 && bytes.length <= MAX_BODY, 400);
            try {
                body = MerchantService.JSON.readValue(bytes, new TypeReference<Map<String,Object>>() {});
            } catch (tools.jackson.core.JacksonException malformed) {
                throw new Rejected(400);
            }
            require(body != null, 400);
        }
        String binding = route.name().equals("accept") ? acceptance.bindingFor(e.getRequestURI().toString()) : null;
        require(online.check(route.area(), raw, id, binding), 401);
        var actor = new Actor(jwt.getClaimAsString("domain"), UUID.fromString(Objects.requireNonNull(jwt.getSubject())), id, binding);
        return service.execute(actor, route, e.getRequestURI().toString(), key, Objects.requireNonNull(body));
    }

    private void handle(HttpExchange e) throws IOException {
        long start = System.nanoTime();
        try (e) {
            String supplied = single(e.getRequestHeaders(), "X-Request-Id");
            boolean valid = supplied.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}");
            UUID id = valid ? UUID.fromString(supplied) : UUID.randomUUID();
            var route = MerchantRoute.match(e.getRequestMethod(), e.getRequestURI().toString());
            int status = 200;
            String payload = "";
            try {
                require(valid, 401);
                payload = dispatch(e, id, route);
            } catch (Rejected rejection) {
                status = rejection.status;
            } catch (DuplicateKeyException conflict) {
                status = 409;
            } catch (RuntimeException unavailable) {
                status = 503;
                LoggerFactory.getLogger(MerchantHttp.class).warn("merchant-failure request={} type={}",
                        id, unavailable.getClass().getSimpleName());
            }
            if (status != 200) payload = "{\"error\":\"" + HttpStatus.valueOf(status).name() + "\"}";
            byte[] body = payload.getBytes(StandardCharsets.UTF_8);
            LoggerFactory.getLogger(MerchantHttp.class).info("merchant request={} route={} result={} elapsedUs={}",
                    id, route == null ? "unknown" : route.name(), status, (System.nanoTime() - start) / 1000);
            e.getResponseHeaders().set("Content-Type", "application/json");
            e.getResponseHeaders().set("Cache-Control", "no-store");
            e.sendResponseHeaders(status, body.length);
            e.getResponseBody().write(body);
        }
    }

    @Override
    public void close() {
        server.stop(0);
        threads.shutdownNow();
        online.close();
    }
}
