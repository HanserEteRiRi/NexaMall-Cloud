package com.nexamall.trade;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import com.sun.net.httpserver.HttpServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

@Component
@Profile("local")
@ConditionalOnProperty(name = "trade.role", havingValue = "worker")
final class TradeWorker {
    private static final Logger LOG = LoggerFactory.getLogger(TradeWorker.class);
    private final ScheduledExecutorService workers;
    private final LocalWorker due;
    private final long interval;
    private final HttpServer health;

    TradeWorker(Environment env, LocalWorker due) throws IOException {
        this.due = due;
        interval = env.getProperty("trade.worker.interval-ms", Long.class, 1000L);
        int threads = env.getProperty("trade.worker.parallelism", Integer.class, 2);
        if (threads < 1 || threads > 16 || interval < 50) {
            throw new IllegalArgumentException("Invalid trade worker limits");
        }
        String host = switch (env.getProperty("trade.worker.mode", "local")) {
            case "local" -> "127.0.0.1";
            case "container" -> "0.0.0.0";
            default -> throw new IllegalArgumentException("Invalid worker binding");
        };
        workers = Executors.newScheduledThreadPool(threads);
        health = HttpServer.create(new InetSocketAddress(host,
                env.getProperty("trade.worker.port", Integer.class, 9081)), 8);
        health.createContext("/health", request -> {
            try (request) {
                request.sendResponseHeaders(workers.isShutdown() ? 503 : 200, -1);
            }
        });
    }

    @EventListener(ApplicationReadyEvent.class)
    void start() {
        schedule("due", () -> due.due(false));
        health.start();
        LOG.info("trade-worker-listener port={}", health.getAddress().getPort());
    }

    private void schedule(String task, Runnable action) {
        workers.scheduleWithFixedDelay(() -> {
            try {
                action.run();
            } catch (RuntimeException failure) {
                LOG.warn("task={} retry after {}", task, failure.getClass().getSimpleName());
            }
        }, 0, interval, TimeUnit.MILLISECONDS);
    }

    @EventListener(ContextClosedEvent.class)
    void stop() throws InterruptedException {
        workers.shutdown();
        health.stop(0);
        if (!workers.awaitTermination(5, TimeUnit.SECONDS)) {
            workers.shutdownNow();
        }
        LOG.info("trade-worker-stopped");
    }
}
