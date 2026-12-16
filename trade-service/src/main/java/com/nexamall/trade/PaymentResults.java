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
                      InventoryClient inventory, LocalCheckpoint checkpoint,
                      @Value("${trade.kafka:127.0.0.1:9092}") String broker) {
    private static final Logger LOG = LoggerFactory.getLogger(PaymentResults.class);
    private static final String TOPIC = "payment.results.v1";

    void consume(int count) {
        try (var consumer = new KafkaConsumer<String, byte[]>(Map.of(
                "bootstrap.servers", broker, "group.id", "trade-payment-results-v1", "enable.auto.commit", false,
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
                    String result = receive(record);
                    LOG.info("payment-inbox={} purchase={} partition={} offset={}",
                            result, record.key(), record.partition(), record.offset());
                    checkpoint.reach("payment-inbox");
                    consumer.commitSync(Map.of(new TopicPartition(TOPIC, record.partition()),
                            new OffsetAndMetadata(record.offset() + 1)));
                    handled++;
                }
            }
        }
    }

    private static UUID id(String value) {
        UUID parsed = UUID.fromString(value);
        if (!parsed.toString().equals(value)) throw new IllegalArgumentException("Invalid UUID");
        return parsed;
    }

    private record Purchase(String phase, long total, String currency, UUID paidAttempt) {}

    String receive(ConsumerRecord<String, byte[]> record) {
        return tx.execute(status -> apply(record));
    }

    private String apply(ConsumerRecord<String, byte[]> record) {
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
        var operation = event.getOutcome().getOperation();
        if (!operation.getPurchaseId().equals(record.key()) || event.getOutcome().getStatus() != Status.PAID
                || operation.getShopId() != 0 || !operation.getRefundId().isEmpty()) {
            return isolate(record, "INVALID");
        }
        var order = db.query("""
                SELECT phase,total,currency,paid_attempt_id FROM trade.purchase WHERE id=? FOR UPDATE
                """, (rs, row) -> new Purchase(rs.getString(1), rs.getLong(2), rs.getString(3),
                        rs.getObject(4, UUID.class)), purchase).stream().findFirst().orElse(null);
        if (order == null) return isolate(record, "UNKNOWN_PURCHASE");
        if (order.total != operation.getAmount() || !order.currency.equals(operation.getCurrency())) {
            return isolate(record, "AMOUNT_CONFLICT");
        }
        boolean replay = order.phase.equals("PAID") && attempt.equals(order.paidAttempt);
        if (!replay && (!order.phase.equals("AWAITING_PAYMENT") || Boolean.TRUE.equals(db.queryForObject(
                "SELECT EXISTS (SELECT FROM trade.purchase WHERE paid_attempt_id=?)", Boolean.class, attempt)))) {
            return isolate(record, "PAYMENT_CONFLICT");
        }
        if (db.update("""
                INSERT INTO trade.payment_inbox(event_id,purchase_id,payload) VALUES (?,?,?)
                ON CONFLICT DO NOTHING
                """, eventId, purchase, record.value()) == 0) {
            byte[] prior = db.queryForObject("SELECT payload FROM trade.payment_inbox WHERE event_id=?",
                    byte[].class, eventId);
            return Arrays.equals(prior, record.value()) ? "DUPLICATE" : isolate(record, "ID_CONFLICT");
        }
        // A second event for the same successful attempt must not restart confirmation.
        if (replay) return "REPLAY";
        db.update("UPDATE trade.purchase SET phase='PAID',paid_attempt_id=? WHERE id=?", attempt, purchase);
        db.update("UPDATE trade.line SET state='CONFIRMING' WHERE purchase_id=? AND state='RESERVED'", purchase);
        return "APPLIED";
    }

    private String isolate(ConsumerRecord<String, byte[]> record, String reason) {
        String payload = record.value() == null ? null : Base64.getEncoder().encodeToString(record.value());
        notices.isolate(record.topic(), record.partition(), record.offset(), record.key(), payload, reason);
        return reason;
    }

    void advance(UUID purchaseId) {
        UUID trace = Ids.v7();
        while (true) {
            var line = tx.execute(status -> next(purchaseId));
            if (line == null) {
                LOG.info("payment-confirmed purchase={}", purchaseId);
                return;
            }
            Result result = inventory.confirm(trace, line);
            if (result != Result.CONFIRMED) {
                throw new IllegalStateException("Unconfirmed reservation " + line.reservationId() + " result=" + result);
            }
            checkpoint.reach("confirmed");
            trades.move(line.reservationId(), "CONFIRMING", "CONFIRMED");
        }
    }

    private TradeMapper.Line next(UUID purchaseId) {
        if (!"PAID".equals(trades.lock(purchaseId))) throw new IllegalStateException("Payment required");
        var lines = trades.lines(purchaseId);
        if (lines.isEmpty()) throw new IllegalStateException("Missing purchase lines");
        for (var line : lines) {
            if (line.state().equals("CONFIRMING")) return line;
            if (!line.state().equals("CONFIRMED")) throw new IllegalStateException("Unexpected line " + line);
        }
        db.update("""
                UPDATE trade.shop_order SET fulfillment='READY'
                 WHERE purchase_id=? AND fulfillment='BLOCKED'
                """, purchaseId);
        return null;
    }
}
