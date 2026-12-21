package com.nexamall.trade;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import com.sun.net.httpserver.HttpServer;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.StringDeserializer;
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
    private final PaymentCommands payments;
    private final RefundChecks refunds;
    private final Recovery recovery;
    private final LocalKafka kafka;
    private final Set<String> active;
    private final List<InboxLoop<?>> loops = new ArrayList<>();
    private final List<Thread> consumers = new ArrayList<>();
    private final long interval;
    private final HttpServer health;

    TradeWorker(Environment env, LocalWorker due, LocalKafka kafka, PaymentResults results,
                PaymentCommands payments, RefundChecks refunds, Recovery recovery) throws IOException {
        this.kafka = kafka;
        this.payments = payments;
        this.refunds = refunds;
        this.recovery = recovery;
        active = Set.of(env.getProperty("trade.worker.tasks", "due,publish,notice,results,check,refund,resume").split(",", -1));
        if (!Set.of("due", "publish", "notice", "results", "check", "refund", "resume").containsAll(active)) {
            throw new IllegalArgumentException("Unknown worker task");
        }
        String broker = env.getProperty("trade.kafka", "127.0.0.1:9092");
        if (active.contains("notice")) {
            loops.add(new InboxLoop<>("trade.awaiting-payment.v1", "payment-notice-v1",
                    broker, StringDeserializer::new, kafka::receive));
        }
        if (active.contains("results")) {
            loops.add(new InboxLoop<>("payment.results.v1", "trade-payment-results-v1",
                    broker, ByteArrayDeserializer::new, results::applyAndCheckpoint));
        }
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
                request.sendResponseHeaders(workers.isShutdown() ||
                        consumers.stream().anyMatch(t -> !t.isAlive()) ? 503 : 200, -1);
            }
        });
    }

    @EventListener(ApplicationReadyEvent.class)
    void start() {
        if (active.contains("due")) schedule("due", () -> due.due(false));
        if (active.contains("check")) schedule("check", payments::pollDue);
        if (active.contains("refund")) schedule("refund", refunds::poll);
        if (active.contains("resume")) schedule("resume", recovery::poll);
        if (active.contains("publish")) schedule("publish", () -> kafka.publish(10));
        for (var loop : loops) consumers.add(Thread.ofPlatform().start(loop));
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
        loops.forEach(InboxLoop::stop);
        workers.shutdown();
        health.stop(0);
        if (!workers.awaitTermination(5, TimeUnit.SECONDS)) {
            workers.shutdownNow();
        }
        for (var thread : consumers) {
            thread.join(3000);
            if (thread.isAlive()) thread.interrupt();
        }
        LOG.info("trade-worker-stopped");
    }
}
