package com.nexamall.identity;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

@Component
final class IdentityHttp implements ApplicationRunner, AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(IdentityHttp.class);
    private final IdentityStore store;
    private final Accounts accounts;
    private final LocalMail mail;
    private final ResetRequests resets;
    private final int port;
    private final java.util.concurrent.ExecutorService workers = Executors.newFixedThreadPool(4);
    private HttpServer server;

    IdentityHttp(IdentityStore store, Accounts accounts, LocalMail mail, ResetRequests resets,
                 @Value("${identity.port:9081}") int port) {
        this.mail = mail;
        this.resets = resets;
        this.store = store;
        this.accounts = accounts;
        this.port = port;
    }

    @Override
    public void run(ApplicationArguments ignored) throws IOException {
        if (!store.ready()) throw new IllegalStateException("Invalid runtime database or role");
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 32);
        server.createContext("/", this::handle);
        server.setExecutor(workers);
        server.start();
        LOG.info("identity-ready port={}", server.getAddress().getPort());
    }

    private void handle(HttpExchange exchange) throws IOException {
        var request = UUID.randomUUID();
        try (exchange) {
            exchange.getResponseHeaders().set("X-Request-Id", request.toString());
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=UTF-8");
            Reply result;
            try {
                result = route(exchange, request);
            } catch (IllegalArgumentException invalid) {
                result = new Reply(400, "INVALID_REQUEST");
            } catch (RuntimeException error) {
                result = new Reply(503, "UNAVAILABLE");
            }
            LOG.info("identity request={} result={}", request, result.code());
            byte[] bytes = result.code().getBytes(UTF_8);
            exchange.sendResponseHeaders(result.status(), bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }

    private record Reply(int status, String code) {}

    private static Map<String, String> form(HttpExchange exchange, Set<String> fields) throws IOException {
        String type = exchange.getRequestHeaders().getFirst("Content-Type");
        if (!"application/x-www-form-urlencoded".equalsIgnoreCase(type)) throw new IllegalArgumentException();
        byte[] bytes = exchange.getRequestBody().readNBytes(4097);
        if (bytes.length > 4096) throw new IllegalArgumentException();
        var values = new HashMap<String, String>();
        for (String entry : new String(bytes, UTF_8).split("&", -1)) {
            int split = entry.indexOf('=');
            if (split <= 0) throw new IllegalArgumentException();
            String name = entry.substring(0, split);
            String value = URLDecoder.decode(entry.substring(split + 1), UTF_8);
            if (!fields.contains(name) || values.put(name, value) != null || value.indexOf('\uFFFD') >= 0) {
                throw new IllegalArgumentException();
            }
        }
        if (values.size() != fields.size()) throw new IllegalArgumentException();
        return values;
    }

    private Reply route(HttpExchange exchange, UUID request) throws IOException {
        if ("GET".equals(exchange.getRequestMethod()) && "/health".equals(exchange.getRequestURI().toString())) {
            return store.ready() ? new Reply(200, "OK") : new Reply(503, "UNAVAILABLE");
        }
        String path = exchange.getRequestURI().toString();
        String domain = switch (path) {
            case "/buyer/register", "/buyer/activate", "/buyer/forgot", "/buyer/reset" -> "BUYER";
            case "/merchant/register", "/merchant/activate", "/merchant/forgot", "/merchant/reset" -> "MERCHANT";
            default -> null;
        };
        if (domain == null) return new Reply(404, "NOT_FOUND");
        if (!"POST".equals(exchange.getRequestMethod())) return new Reply(405, "METHOD_NOT_ALLOWED");
        if (path.endsWith("/activate") || path.endsWith("/reset")) {
            var fields = form(exchange, Set.of("token", "password"));
            String password = fields.get("password");
            if (!PasswordPolicy.accepts(password)) return new Reply(400, "INVALID_PASSWORD");
            boolean changed = accounts.change(domain, path.endsWith("/activate"), fields.get("token"), password, request);
            return changed ? new Reply(200, "OK") : new Reply(400, "INVALID_CREDENTIAL");
        }
        Email email = Email.parse(form(exchange, Set.of("email")).get("email"));
        if (path.endsWith("/forgot")) resets.accept(domain, email, request);
        else mail.enqueue(accounts.register(domain, email, request));
        return new Reply(202, "ACCEPTED");
    }

    @Override
    public void close() {
        if (server != null) server.stop(1);
        workers.shutdownNow();
    }
}
