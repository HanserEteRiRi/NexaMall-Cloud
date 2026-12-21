package com.nexamall.trade;

import com.nexamall.telemetry.Signals;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;

import com.nexamall.telemetry.Calls;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.grpc.StatusRuntimeException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.Environment;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;

// Isolated local tests only. The caller supplies buyer scope, not an authenticated identity.
@Component
@Profile("local")
@ConditionalOnProperty(name = "trade.role", havingValue = "api")
final class TradeApi {
    private static final Logger LOG = LoggerFactory.getLogger(TradeApi.class);
    private static final Map<String, Set<String>> FIELDS = Map.of(
            "/probe", Set.of("target"),
            "/submit", Set.of("buyer", "key", "items"),
            "/query", Set.of("buyer", "key"),
            "/pay", Set.of("buyer", "key", "payment-key"),
            "/refund", Set.of("buyer", "key", "shop", "refund-key"));
    private static final int MAX_BODY = 8192;

    private final LocalCheckout checkout;
    private final TradeMapper trades;
    private final TradeSaga saga;
    private final PaymentCommands payments;
    private final InventoryClient inventory;
    private final InventoryClient control;
    private final Semaphore permits;
    private final InetSocketAddress address;
    private final boolean metrics;
    private final String sampleInstance;
    private HttpServer server;
    private ExecutorService executor;
    private volatile boolean accepting;

    TradeApi(LocalCheckout checkout, TradeMapper trades, TradeSaga saga, PaymentCommands payments,
             InventoryClient inventory, Environment env) {
        this.checkout = checkout;
        this.trades = trades;
        this.saga = saga;
        this.payments = payments;
        metrics = env.getProperty("nm.metrics.enabled", Boolean.class, false);
        String hostname = env.getProperty("HOSTNAME", "");
        sampleInstance = env.getProperty("trade.api.report-instance", Boolean.class, false)
                && hostname.matches("trade-api-[a-z0-9]+-[a-z0-9]{5}") ? hostname : null;
        int limit = env.getProperty("trade.api.parallelism", Integer.class, 4);
        if (limit < 1 || limit > 64) throw new IllegalArgumentException("Invalid API parallelism");
        permits = new Semaphore(limit);
        String host = switch (env.getProperty("trade.api.mode", "local")) {
            case "local" -> "127.0.0.1";
            case "container" -> "0.0.0.0";
            default -> throw new IllegalArgumentException("Invalid API mode");
        };
        address = new InetSocketAddress(host, env.getProperty("trade.api.port", Integer.class, 9080));
        this.inventory = inventory;
        control = env.getProperty("trade.probe", Boolean.class, false)
                && "headless".equals(env.getProperty("trade.inventory.mode"))
                ? new InventoryClient("container", 9090) : null;
    }

    @EventListener(ApplicationReadyEvent.class)
    synchronized void start() throws IOException {
        server = HttpServer.create(address, 32);
        executor = Executors.newVirtualThreadPerTaskExecutor();
        server.setExecutor(executor);
        server.createContext("/", metrics ? Calls.http(this::handle) : this::handle);
        accepting = true;
        server.start();
        LOG.info("trade-api-listener port={}", server.getAddress().getPort());
    }

    @EventListener(ContextClosedEvent.class)
    synchronized void stop() {
        accepting = false;
        if (server != null) {
            LOG.info("trade-api-draining");
            server.stop(10);
            executor.shutdownNow();
            if (control != null) control.close();
            LOG.info("trade-api-stopped");
        }
    }

    private record Response(int code, String text) {}

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            Response response;
            try {
                response = route(exchange);
            } catch (IllegalArgumentException | ArithmeticException invalid) {
                response = new Response(400, "INVALID_ARGUMENT");
            } catch (StatusRuntimeException | DataAccessException unavailable) {
                response = new Response(503, "UNAVAILABLE");
            } catch (RuntimeException unexpected) {
                LOG.error("trade-api error={}", unexpected.getClass().getName());
                response = new Response(500, "INTERNAL_ERROR");
            }
            byte[] bytes = response.text().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
            if (sampleInstance != null) exchange.getResponseHeaders().set("X-NM-Pod", sampleInstance);
            exchange.sendResponseHeaders(response.code(), bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }

    private Response route(HttpExchange exchange) throws IOException {
        if (!accepting) return new Response(503, "DRAINING");
        String path = exchange.getRequestURI().getRawPath();
        String method = exchange.getRequestMethod();
        if (exchange.getRequestURI().getRawQuery() != null) return new Response(400, "INVALID_ARGUMENT");
        if ("/ready".equals(path) || "/live".equals(path)) {
            return "GET".equals(method) ? new Response(200, "OK") : new Response(405, "METHOD_NOT_ALLOWED");
        }
        if (!FIELDS.containsKey(path)) return new Response(404, "NOT_FOUND");
        if (!"POST".equals(method)) return new Response(405, "METHOD_NOT_ALLOWED");
        String type = exchange.getRequestHeaders().getFirst("Content-Type");
        if (type == null || !"application/x-www-form-urlencoded".equalsIgnoreCase(type.split(";", 2)[0].trim())) {
            return new Response(415, "UNSUPPORTED_MEDIA_TYPE");
        }
        if (!permits.tryAcquire()) return new Response(503, "BUSY");
        try {
            byte[] body = exchange.getRequestBody().readNBytes(MAX_BODY + 1);
            if (body.length > MAX_BODY) return new Response(413, "TOO_LARGE");
            var fields = parse(new String(body, StandardCharsets.UTF_8), FIELDS.get(path));
            if (!accepting) return new Response(503, "DRAINING");
            return execute(path, fields);
        } finally {
            permits.release();
        }
    }

    private static Map<String, String> parse(String body, Set<String> required) {
        var fields = new HashMap<String, String>();
        for (String part : body.split("&", -1)) {
            int i = part.indexOf('=');
            if (i <= 0) throw new IllegalArgumentException();
            String name = URLDecoder.decode(part.substring(0, i), StandardCharsets.UTF_8);
            String value = URLDecoder.decode(part.substring(i + 1), StandardCharsets.UTF_8);
            if (value.isBlank() || value.indexOf('\uFFFD') >= 0 || value.chars().anyMatch(Character::isISOControl)
                    || (!name.equals("items") && value.length() > 256) || fields.put(name, value) != null) {
                throw new IllegalArgumentException();
            }
        }
        if (!fields.keySet().equals(required)) throw new IllegalArgumentException();
        return fields;
    }

    private static long positive(String value) {
        long number = Long.parseLong(value);
        if (number <= 0) throw new IllegalArgumentException();
        return number;
    }

    private Response execute(String path, Map<String, String> fields) {
        if (path.equals("/probe")) {
            if (control == null) return new Response(404, "NOT_FOUND");
            var client = switch (fields.get("target")) {
                case "cluster" -> control;
                case "headless" -> inventory;
                default -> throw new IllegalArgumentException("Unknown probe");
            };
            UUID trace = Ids.v7();
            int errors = 0;
            for (int i = 0; i < 12; i++) {
                try {
                    if (client.find(trace, trace).getResult() != com.nexamall.inventory.v1.Result.NOT_FOUND) errors++;
                } catch (StatusRuntimeException unavailable) {
                    errors++;
                }
            }
            return new Response(200, "trace=" + trace + " errors=" + errors);
        }
        long buyer = positive(fields.get("buyer"));
        String key = fields.get("key");
        long shop = path.equals("/refund") ? positive(fields.get("shop")) : 0L;
        if (path.equals("/submit")) {
            try (var trace = Signals.open("http.submit", null)) {
                var purchase = checkout.prepare(buyer, key, fields.get("items"));
                trace.purchase(purchase.id().toString());
                trace.log("submit.result");
                if ("PARAMETER_CONFLICT".equals(purchase.phase())) return new Response(409, "PARAMETER_CONFLICT");
                return state(purchase.id(), saga.run(purchase.id(), UUID.randomUUID(), false));
            }
        }
        var purchase = trades.find(buyer, key);
        if (purchase == null) return new Response(404, "NOT_FOUND");
        if (path.equals("/query")) return state(purchase.id(), purchase.phase());

        // Once the order has advanced, replay can only look up an existing payment attempt.
        String action = path.equals("/refund") ? "refund"
                : "AWAITING_PAYMENT".equals(purchase.phase()) ? "pay" : "query-pay";
        try (var trace = Signals.open("http." + action, purchase.id().toString())) {
            var reply = payments.invoke(action, purchase, fields.getOrDefault("payment-key", ""),
                    shop, fields.getOrDefault("refund-key", ""));
            trace.refund(reply.getOperation().getRefundId());
            trace.log("payment." + reply.getStatus().name());
            int code = switch (reply.getStatus()) {
                case CONFLICT, NOT_FOUND -> 409;
                default -> 200;
            };
            return new Response(code, PaymentCommands.result(action, purchase.id(), reply));
        }
    }

    private static Response state(UUID id, String phase) {
        return new Response(200, "purchase=" + id + " status=" + phase);
    }
}
