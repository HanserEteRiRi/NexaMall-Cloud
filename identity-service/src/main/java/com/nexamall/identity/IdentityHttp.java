package com.nexamall.identity;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.IOException;
import java.net.InetSocketAddress;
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
    private final int port;
    private final java.util.concurrent.ExecutorService workers = Executors.newFixedThreadPool(4);
    private HttpServer server;

    IdentityHttp(IdentityStore store, @Value("${identity.port:9081}") int port) {
        this.store = store;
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
                result = route(exchange);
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

    private Reply route(HttpExchange exchange) {
        if ("GET".equals(exchange.getRequestMethod()) && "/health".equals(exchange.getRequestURI().toString())) {
            return store.ready() ? new Reply(200, "OK") : new Reply(503, "UNAVAILABLE");
        }
        return new Reply(404, "NOT_FOUND");
    }

    @Override
    public void close() {
        if (server != null) server.stop(1);
        workers.shutdownNow();
    }
}
