package com.nexamall.payment;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import com.sun.net.httpserver.HttpServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Component
@Profile("local")
@ConditionalOnProperty(name = "payment.role", havingValue = "worker")
@DependsOnDatabaseInitialization
final class PaymentWorker implements InitializingBean, DisposableBean {
    private static final Logger LOG = LoggerFactory.getLogger(PaymentWorker.class);
    private final List<PaymentTask> tasks;
    private final InetSocketAddress address;
    private final int interval;
    private final int grace;
    private final CountDownLatch stopped = new CountDownLatch(1);
    private final ScheduledExecutorService executor =
            Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().name("payment-worker").factory());
    private HttpServer health;
    private volatile ScheduledFuture<?> polling;

    PaymentWorker(List<PaymentTask> tasks,
                  @Value("${payment.worker.mode:local}") String mode,
                  @Value("${payment.worker.port:9081}") int port,
                  @Value("${payment.worker.interval-ms:1000}") int interval,
                  @Value("${payment.shutdown-seconds:5}") int grace) {
        if (tasks.isEmpty() || interval < 50 || grace < 1) {
            throw new IllegalArgumentException("Payment worker requires tasks, delay >= 50ms and positive grace");
        }
        String host = switch (mode) {
            case "local" -> "127.0.0.1";
            case "container" -> "0.0.0.0";
            default -> throw new IllegalArgumentException("Invalid payment worker binding");
        };
        this.tasks = List.copyOf(tasks);
        this.address = new InetSocketAddress(host, port);
        this.interval = interval;
        this.grace = grace;
    }

    @Override
    public void afterPropertiesSet() throws IOException {
        health = HttpServer.create(address, 0);
        health.createContext("/health", exchange -> {
            try (exchange) {
                boolean running = polling != null && !polling.isDone() && !executor.isShutdown();
                exchange.sendResponseHeaders(running ? 200 : 503, -1);
            }
        });
        health.start();
        polling = executor.scheduleWithFixedDelay(this::runTasks, 0, interval, TimeUnit.MILLISECONDS);
        LOG.info("payment-worker-listener port={} tasks={}", health.getAddress().getPort(), tasks.size());
    }

    private void runTasks() {
        for (var task : tasks) {
            if (executor.isShutdown()) return;
            try {
                task.runOnce();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception failure) {
                LOG.warn("payment-worker task={} failure={}", task.getClass().getName(), failure.getClass().getName());
            }
        }
    }

    void awaitTermination() throws InterruptedException {
        stopped.await();
    }

    @Override
    public void destroy() {
        executor.shutdown();
        health.stop(0);
        try {
            if (!executor.awaitTermination(grace, TimeUnit.SECONDS)) executor.shutdownNow();
        } catch (InterruptedException interrupted) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        } finally {
            stopped.countDown();
            LOG.info("payment-worker-stopped");
        }
    }
}
