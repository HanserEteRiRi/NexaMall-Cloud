package com.nexamall.trade;

import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import com.google.protobuf.InvalidProtocolBufferException;
import com.nexamall.inventory.v1.Result;
import com.nexamall.payment.v1.ResultEvent;
import com.nexamall.payment.v1.Status;
import com.nexamall.telemetry.Signals;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

@Component
@Profile("local")
record PaymentResults(JdbcTemplate db, TransactionTemplate tx, TradeMapper trades, NoticeMapper notices,
                      InventoryClient inventory, LocalCheckpoint checkpoint, RefundSaga refunds,
                      @Value("${trade.kafka:127.0.0.1:9092}") String broker) {
    private static final Logger LOG = LoggerFactory.getLogger(PaymentResults.class);
    private static final String TOPIC = "payment.results.v1";
    private static final String GROUP = "trade-payment-results-v1";

    void consume(int count) {
        try (var consumer = new KafkaConsumer<String, byte[]>(Map.of(
                "bootstrap.servers", broker, "group.id", GROUP, "enable.auto.commit", false,
                "group.protocol", "classic", "session.timeout.ms", 12000, "heartbeat.interval.ms", 3000,
                "max.poll.records", 1, "auto.offset.reset", "earliest"),
                new StringDeserializer(), new ByteArrayDeserializer())) {
            consumer.subscribe(List.of(TOPIC));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(90);
            int handled = 0;
            while (handled < count) {
                if (System.nanoTime() > deadline) {
                    throw new IllegalStateException("Received " + handled + " of " + count);
                }
                for (var record : consumer.poll(Duration.ofSeconds(1))) {
                    applyAndCheckpoint(record);
                    KafkaMetrics.commit(GROUP, () -> consumer.commitSync(Map.of(
                            new TopicPartition(TOPIC, record.partition()), new OffsetAndMetadata(record.offset() + 1))));
                    handled++;
                }
            }
        }
    }

    void applyAndCheckpoint(ConsumerRecord<String, byte[]> record) {
        String result = receive(record);
        LOG.info("payment-inbox={} purchase={} partition={} offset={}",
                result, record.key(), record.partition(), record.offset());
        checkpoint.reach("payment-inbox");
    }

    private static UUID id(String value) {
        UUID parsed = UUID.fromString(value);
        if (!parsed.toString().equals(value)) throw new IllegalArgumentException("Invalid UUID");
        return parsed;
    }

    private record Purchase(String phase, long total, String currency, UUID finalAttempt, boolean expired) {}

    String receive(ConsumerRecord<String, byte[]> record) {
        return KafkaMetrics.receive(record, s -> tx.execute(status -> apply(record, s)));
    }

    private String apply(ConsumerRecord<String, byte[]> record, Signals s) {
        if (record.value() == null) return isolate(record, "INVALID");
        ResultEvent event;
        UUID eventId, purchase, attempt;
        try {
            event = ResultEvent.parseFrom(record.value());
            eventId = id(event.getEventId());
            purchase = id(event.getOutcome().getOperation().getPurchaseId());
            attempt = id(event.getOutcome().getOperation().getAttemptId());
        } catch (InvalidProtocolBufferException | IllegalArgumentException invalid) {
            return isolate(record, "INVALID");
        }
        s.event(eventId.toString());
        var operation = event.getOutcome().getOperation();
        Status outcome = event.getOutcome().getStatus();
        boolean paid = outcome == Status.PAID;
        if (!operation.getPurchaseId().equals(record.key())) return isolate(record, "INVALID");
        var order = db.query("""
                SELECT phase,total,currency,COALESCE(paid_attempt_id,closed_attempt_id),expires_at <= clock_timestamp()
                  FROM trade.purchase WHERE id=? FOR UPDATE
                """, (rs, row) -> new Purchase(rs.getString(1), rs.getLong(2), rs.getString(3),
                        rs.getObject(4, UUID.class), rs.getBoolean(5)), purchase).stream().findFirst().orElse(null);
        if (order == null) return isolate(record, "UNKNOWN_PURCHASE");
        if (outcome == Status.REFUNDED || outcome == Status.FAILED) {
            UUID refund;
            try {
                refund = id(operation.getRefundId());
                s.refund(refund.toString());
            } catch (IllegalArgumentException invalid) {
                return isolate(record, "INVALID");
            }
            if (!order.phase.equals("PAID") || !attempt.equals(order.finalAttempt)) {
                return isolate(record, "PAYMENT_CONFLICT");
            }
            String prior = refunds.decision(purchase, attempt, refund, operation);
            if (!"PENDING".equals(prior) && !outcome.name().equals(prior)) {
                return isolate(record, "REFUND_CONFLICT");
            }
            String duplicate = remember(record, eventId, purchase);
            if (duplicate != null) return duplicate;
            if (outcome.name().equals(prior)) return "REPLAY";
            refunds.finish(purchase, refund, operation.getShopId(), outcome);
            return "APPLIED";
        }
        if ((!paid && outcome != Status.CLOSED) || operation.getShopId() != 0 || !operation.getRefundId().isEmpty()) {
            return isolate(record, "INVALID");
        }
        if (order.total != operation.getAmount() || !order.currency.equals(operation.getCurrency())) {
            return isolate(record, "AMOUNT_CONFLICT");
        }
        if (!paid && !order.expired) return isolate(record, "PREMATURE_CLOSE");
        boolean replay = attempt.equals(order.finalAttempt) && (paid ? order.phase.equals("PAID")
                : order.phase.equals("CLOSING") || order.phase.equals("CLOSED"));
        if (!replay && (!order.phase.equals("AWAITING_PAYMENT") || Boolean.TRUE.equals(db.queryForObject(
                "SELECT EXISTS (SELECT FROM trade.purchase WHERE COALESCE(paid_attempt_id,closed_attempt_id)=?)",
                Boolean.class, attempt)))) {
            return isolate(record, "PAYMENT_CONFLICT");
        }
        String duplicate = remember(record, eventId, purchase);
        if (duplicate != null) return duplicate;
        db.update("""
                UPDATE trade.payment_review SET status='RESOLVED',retry_at=NULL,last_result=?
                 WHERE purchase_id=?
                """, outcome.name(), purchase);
        // A second event for the same terminal decision must not restart stock work.
        if (replay) return "REPLAY";
        if (paid) {
            db.update("UPDATE trade.purchase SET phase='PAID',paid_attempt_id=? WHERE id=?", attempt, purchase);
        } else {
            db.update("UPDATE trade.purchase SET phase='CLOSING',closed_attempt_id=? WHERE id=?", attempt, purchase);
        }
        db.update("UPDATE trade.line SET state=? WHERE purchase_id=? AND state='RESERVED'",
                paid ? "CONFIRMING" : "RELEASING", purchase);
        return "APPLIED";
    }

    private String remember(ConsumerRecord<String, byte[]> record, UUID eventId, UUID purchase) {
        if (db.update("""
                INSERT INTO trade.payment_inbox(event_id,purchase_id,payload) VALUES (?,?,?)
                ON CONFLICT DO NOTHING
                """, eventId, purchase, record.value()) == 1) return null;
        byte[] prior = db.queryForObject("SELECT payload FROM trade.payment_inbox WHERE event_id=?",
                byte[].class, eventId);
        return Arrays.equals(prior, record.value()) ? "DUPLICATE" : isolate(record, "ID_CONFLICT");
    }

    private String isolate(ConsumerRecord<String, byte[]> record, String reason) {
        String payload = record.value() == null ? null : Base64.getEncoder().encodeToString(record.value());
        notices.isolate(record.topic(), record.partition(), record.offset(), record.key(), payload, reason);
        return reason;
    }

    void advance(UUID purchaseId) {
        advance(purchaseId, () -> { });
    }

    void advance(UUID purchaseId, Runnable guard) {
        UUID trace = Ids.v7();
        while (true) {
            var step = tx.execute(status -> {
                guard.run();
                return next(purchaseId);
            });
            var line = step.line;
            if (line == null) {
                if (step.paid) refunds.restock(purchaseId, trace, guard);
                LOG.info("payment-{} purchase={}", step.paid ? "confirmed" : "closed", purchaseId);
                return;
            }
            Result result = step.paid ? inventory.confirm(trace, line) : inventory.release(trace, line);
            if (result != (step.paid ? Result.CONFIRMED : Result.RELEASED)) {
                throw new IllegalStateException("Unexpected reservation " + line.reservationId() + " result=" + result);
            }
            checkpoint.reach(step.paid ? "confirmed" : "released");
            tx.executeWithoutResult(status -> {
                guard.run();
                trades.move(line.reservationId(), line.state(), result.name());
            });
        }
    }

    private record Step(boolean paid, TradeMapper.Line line) {}

    private Step next(UUID purchaseId) {
        String phase = trades.lock(purchaseId);
        if ("CLOSED".equals(phase)) return new Step(false, null);
        boolean paid = "PAID".equals(phase);
        if (!paid && !"CLOSING".equals(phase)) throw new IllegalStateException("Payment decision required");
        var lines = trades.lines(purchaseId);
        if (lines.isEmpty()) throw new IllegalStateException("Missing purchase lines");
        for (var line : lines) {
            if (line.state().equals(paid ? "CONFIRMING" : "RELEASING")) return new Step(paid, line);
            if (!line.state().equals(paid ? "CONFIRMED" : "RELEASED")) {
                throw new IllegalStateException("Unexpected line " + line);
            }
        }
        if (!paid) {
            db.update("UPDATE trade.purchase SET phase='CLOSED' WHERE id=?", purchaseId);
            return new Step(false, null);
        }
        db.update("""
                UPDATE trade.shop_order SET fulfillment='READY'
                 WHERE purchase_id=? AND fulfillment='BLOCKED'
                """, purchaseId);
        return new Step(true, null);
    }
}
