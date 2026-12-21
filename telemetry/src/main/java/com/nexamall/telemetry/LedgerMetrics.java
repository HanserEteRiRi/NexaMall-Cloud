package com.nexamall.telemetry;

import java.sql.SQLException;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import javax.sql.DataSource;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;

/** One read-only snapshot per role. Scrapes never run SQL or wait for a connection. */
final class LedgerMetrics implements MeterBinder, AutoCloseable {
    private static final String TRADE = """
            WITH restocks AS (
                SELECT r.purchase_id,r.status_since FROM trade.refund r
                JOIN trade.refund_line d USING(refund_id)
                WHERE r.status='REFUNDED' AND d.state='PENDING'
            ), recovery AS (
                SELECT id,phase_since AS since FROM trade.purchase
                 WHERE phase IN ('PREPARING','COMPENSATING','CANCELLING','FAILING','CLOSING')
                UNION ALL
                SELECT id,phase_since FROM trade.purchase p WHERE phase='PAID'
                   AND (EXISTS (SELECT FROM trade.line WHERE purchase_id=p.id AND state='CONFIRMING')
                        OR EXISTS (SELECT FROM trade.shop_order WHERE purchase_id=p.id AND fulfillment='BLOCKED'))
                UNION ALL SELECT purchase_id,status_since FROM restocks
            ), queues AS (
                SELECT 'recovery' AS queue, min(since) AS since FROM recovery GROUP BY id
                UNION ALL SELECT 'compensation',phase_since FROM trade.purchase
                    WHERE phase IN ('COMPENSATING','CANCELLING','FAILING','CLOSING')
                UNION ALL SELECT 'confirmation',p.phase_since FROM trade.purchase p
                    JOIN trade.line l ON p.id=l.purchase_id WHERE l.state='CONFIRMING'
                UNION ALL SELECT 'restock',status_since FROM restocks
                UNION ALL SELECT 'payment_check',registered_at FROM trade.payment_review WHERE status<>'RESOLVED'
                UNION ALL SELECT 'refund_check',status_since FROM trade.refund WHERE status='PENDING'
                UNION ALL SELECT 'outbox',due_at FROM trade.work WHERE kind='PUBLISH' AND state<>'DONE'
                UNION ALL SELECT 'due',due_at FROM trade.work
                    WHERE kind='DUE' AND state<>'DONE' AND due_at<=now()
                UNION ALL SELECT 'isolated',isolated_at FROM trade.isolated WHERE resolved_at IS NULL
                UNION ALL SELECT 'expired_lease',recovery_until FROM trade.purchase WHERE recovery_until<=now()
            )
            SELECT queue,count(*),extract(epoch FROM now()-min(since)) FROM queues GROUP BY queue
            UNION ALL SELECT phase,count(*),0 FROM trade.purchase GROUP BY phase
            UNION ALL SELECT 'lease',count(*),0 FROM trade.purchase WHERE recovery_until>now()
            UNION ALL SELECT 'remaining',max(extract(epoch FROM recovery_until-now())),0
                FROM trade.purchase WHERE recovery_until>now()
            UNION ALL SELECT 'generation',max(recovery_generation),0 FROM trade.purchase
            UNION ALL SELECT 'retries',sum(greatest(generation-1,0)),0 FROM trade.work WHERE kind='PUBLISH'
            UNION ALL SELECT 'restocked',count(*),0 FROM trade.refund_line WHERE state='RESTOCKED'
            """;
    private static final String PAYMENT = """
            WITH money AS (
                SELECT sum(amount) AS paid,sum(refunded) AS refunded,sum(refund_pending) AS held
                FROM payment.orders WHERE status='PAID'
            )
            SELECT 'paid',paid,0 FROM money
            UNION ALL SELECT 'refunded',refunded,0 FROM money
            UNION ALL SELECT 'held',held,0 FROM money
            UNION ALL SELECT 'net',paid-refunded,0 FROM money
            UNION ALL SELECT 'charge',count(*),0 FROM payment.attempts WHERE status='UNKNOWN'
            UNION ALL SELECT 'refund',count(*),0 FROM payment.refunds WHERE status='UNKNOWN'
            UNION ALL SELECT 'outbox',count(*),extract(epoch FROM now()-min(created_at))
                FROM payment.outbox WHERE sent_at IS NULL
            UNION ALL SELECT 'retries',sum(greatest(generation-1,0)),0 FROM payment.outbox
            """;
    private static final String INVENTORY = """
            SELECT 'confirmed',sum(quantity),0 FROM public.inventory_reservation WHERE status='CONFIRMED'
            UNION ALL SELECT 'restocked',sum(quantity),0 FROM public.inventory_restock
            UNION ALL SELECT 'reserved',sum(reserved),0 FROM public.inventory
            UNION ALL SELECT 'available',sum(available),0 FROM public.inventory
            """;

    private record Snapshot(Map<String, Double> values, long sampledAt) {}

    private final DataSource source;
    private final String identity;
    private final ScheduledExecutorService sampler = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("ledger-sampler").factory());
    private volatile Snapshot snapshot;
    private volatile boolean healthy;
    private boolean started;

    LedgerMetrics(DataSource source, String service, String role) {
        this.source = source;
        identity = service + "/" + role;
    }

    @Override
    public synchronized void bindTo(MeterRegistry registry) {
        switch (identity) {
            case "trade/worker" -> {
                group(registry, "purchases", "phase", "PREPARING", "AWAITING_PAYMENT", "COMPENSATING",
                        "CANCELLING", "SHORTAGE", "ABANDONED", "FAILING", "FAILED", "REVIEW", "PAID",
                        "CLOSING", "CLOSED");
                queues(registry, "recovery", "compensation", "confirmation", "restock", "payment_check",
                        "refund_check", "outbox", "due", "isolated", "expired_lease");
                gauge(registry, "recovery.leases", "lease");
                gauge(registry, "recovery.remaining.seconds", "remaining");
                gauge(registry, "recovery.generation", "generation");
                gauge(registry, "restocked.lines", "restocked");
                gauge(registry, "outbox.retries", "retries");
            }
            case "payment/server" -> {
                group(registry, "money.jpy", "balance", "paid", "refunded", "held", "net");
                group(registry, "unknown", "operation", "charge", "refund");
                queues(registry, "outbox");
                gauge(registry, "outbox.retries", "retries");
            }
            case "inventory/server" ->
                    group(registry, "stock.units", "effect", "confirmed", "restocked", "reserved", "available");
            default -> { return; }
        }
        Gauge.builder("nm.ledger.refresh.ok", this, m -> m.healthy ? 1 : 0).register(registry);
        Gauge.builder("nm.ledger.snapshot.age.seconds", this, LedgerMetrics::age).register(registry);
        if (!started) {
            started = true;
            sampler.scheduleWithFixedDelay(this::refresh, 0, 5, TimeUnit.SECONDS);
        }
    }

    private void queues(MeterRegistry registry, String... queues) {
        group(registry, "pending", "queue", queues);
        for (String queue : queues) {
            Gauge.builder("nm.ledger.oldest.seconds", this, m -> m.value(queue + ".age"))
                    .tag("queue", queue).register(registry);
        }
    }

    private void group(MeterRegistry registry, String metric, String tag, String... keys) {
        for (String key : keys) {
            Gauge.builder("nm.ledger." + metric, this, m -> m.value(key)).tag(tag, key).register(registry);
        }
    }

    private void gauge(MeterRegistry registry, String metric, String key) {
        Gauge.builder("nm.ledger." + metric, this, m -> m.value(key)).register(registry);
    }

    private double value(String key) {
        var current = snapshot;
        return current == null ? Double.NaN : current.values.getOrDefault(key, 0.0);
    }

    private double age() {
        var current = snapshot;
        return current == null ? Double.NaN : (System.nanoTime() - current.sampledAt) / 1e9;
    }

    private void refresh() {
        try (var db = source.getConnection()) {
            db.setReadOnly(true);
            try (var statement = db.createStatement()) {
                statement.setQueryTimeout(1);
                long sampledAt = System.nanoTime();
                try (var rows = switch (identity) {
                    case "trade/worker" -> statement.executeQuery(TRADE);
                    case "payment/server" -> statement.executeQuery(PAYMENT);
                    case "inventory/server" -> statement.executeQuery(INVENTORY);
                    default -> throw new IllegalStateException("Unexpected ledger role");
                }) {
                    Map<String, Double> values = new HashMap<>();
                    while (rows.next()) {
                        String key = rows.getString(1);
                        values.put(key, rows.getDouble(2));
                        values.put(key + ".age", Math.max(0, rows.getDouble(3)));
                    }
                    snapshot = new Snapshot(Map.copyOf(values), sampledAt);
                    healthy = true;
                }
            }
        } catch (SQLException | RuntimeException failure) {
            healthy = false;
        }
    }

    @Override
    public void close() {
        sampler.shutdownNow();
    }
}
