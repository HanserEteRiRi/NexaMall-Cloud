package com.nexamall.payment;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import com.nexamall.payment.v1.Operation;
import com.nexamall.payment.v1.Outcome;
import com.nexamall.payment.v1.ResultEvent;
import com.nexamall.payment.v1.Status;
import com.nexamall.telemetry.Signals;
import io.micrometer.core.instrument.Metrics;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

record PaymentPublisher(JdbcTemplate db, String pause, int leaseSeconds) {
    private static final Logger LOG = LoggerFactory.getLogger(PaymentPublisher.class);
    private static final String TOPIC = "payment.results.v1";

    private record Lease(UUID id, long generation, Outcome outcome) {}

    @Component
    @Profile("local")
    @ConditionalOnProperty(name = "payment.action", havingValue = "publish")
    record Command(JdbcTemplate db, @Value("${payment.kafka}") String broker,
                   @Value("${payment.count:10}") int limit,
                   @Value("${payment.pause:}") String pause) implements CommandLineRunner {
        @Override
        public void run(String... args) throws Exception {
            var publisher = new PaymentPublisher(db, pause, 45);
            try (var producer = createProducer(broker)) {
                for (int i = 0; i < limit; i++) {
                    var lease = publisher.claim();
                    if (lease == null) return;
                    publisher.publish(producer, lease);
                }
            }
        }
    }

    @Component
    @Profile("local")
    @ConditionalOnProperty(name = "payment.role", havingValue = "worker")
    static final class OutboxTask implements PaymentTask, DisposableBean {
        private final PaymentPublisher publisher;
        private final KafkaProducer<String, byte[]> producer;

        OutboxTask(JdbcTemplate db, @Value("${payment.kafka}") String broker,
                   @Value("${payment.pause:}") String pause,
                   @Value("${payment.worker.lease-seconds:60}") int seconds) {
            if (seconds < 1) throw new IllegalArgumentException("Expected positive payment lease");
            publisher = new PaymentPublisher(db, pause, seconds);
            producer = createProducer(broker);
        }

        @Override
        public void runOnce() throws Exception {
            var lease = publisher.claim();
            if (lease == null) return;
            try {
                publisher.publish(producer, lease);
            } catch (InterruptedException interrupted) {
                throw interrupted;
            } catch (Exception failure) {
                // The broker may already have accepted the event. Keep its ID on retry.
                long delay = 1L << Math.min(5L, lease.generation());
                publisher.db().update("""
                        UPDATE payment.outbox SET lease_until=clock_timestamp()+? * interval '1 second'
                        WHERE event_id=? AND generation=? AND sent_at IS NULL AND lease_until>clock_timestamp()
                        """, delay, lease.id(), lease.generation());
                throw failure;
            }
        }

        @Override
        public void destroy() {
            producer.close(Duration.ofSeconds(2));
        }
    }

    private static KafkaProducer<String, byte[]> createProducer(String broker) {
        return new KafkaProducer<>(Map.of(
                "bootstrap.servers", broker, "acks", "all", "enable.idempotence", true,
                "max.block.ms", 10000, "request.timeout.ms", 10000, "delivery.timeout.ms", 20000),
                new StringSerializer(), new ByteArraySerializer());
    }

    private void publish(KafkaProducer<String, byte[]> producer, Lease lease) throws Exception {
        var event = ResultEvent.newBuilder().setEventId(lease.id().toString())
                .setOutcome(lease.outcome()).build();
        String key = lease.outcome().getOperation().getPurchaseId();
        LOG.info("payment-publish event_id={} purchase={} generation={}", lease.id(), key, lease.generation());
        var record = new ProducerRecord<>(TOPIC, key, event.toByteArray());
        try (var s = Signals.open("outbox.publish", key)) {
            s.event(lease.id().toString());
            s.generation(lease.generation());
            s.refund(lease.outcome().getOperation().getRefundId());
            s.inject(record.headers());
            count("attempt");
            if (lease.generation() > 1) count("retry");
            try {
                send(producer, record, lease, s);
            } catch (Exception failure) {
                count("error");
                s.failure("PUBLISH_ERROR");
                throw failure;
            }
        }
    }

    private static void count(String result) {
        try {
            Metrics.counter("nm.kafka.publish", "topic", TOPIC, "result", result).increment();
        } catch (RuntimeException ignored) {
            // Sending and recording the acknowledgement cannot depend on the registry.
        }
    }

    private void send(KafkaProducer<String, byte[]> producer, ProducerRecord<String, byte[]> record,
                      Lease lease, Signals s) throws Exception {
        var ack = producer.send(record).get(25, TimeUnit.SECONDS);
        count("ack");
        s.log("outbox.ack");
        LOG.info("payment-ack event_id={} partition={} offset={}", lease.id(), ack.partition(), ack.offset());
        if ("ack".equals(pause)) {
            LOG.info("local-checkpoint=ack");
            TimeUnit.SECONDS.sleep(120);
            throw new IllegalStateException("Checkpoint timed out");
        }
        int applied = db.update("""
                UPDATE payment.outbox SET sent_at=clock_timestamp(),lease_until=NULL
                WHERE event_id=? AND generation=? AND sent_at IS NULL AND lease_until>clock_timestamp()
                """, lease.id(), lease.generation());
        count(applied == 1 ? "sent" : "stale");
        s.log(applied == 1 ? "outbox.sent" : "outbox.stale");
        LOG.info("payment-published event_id={} applied={}", lease.id(), applied);
    }

    private Lease claim() {
        return db.query("""
                WITH candidate AS (
                    SELECT event_id FROM payment.outbox
                    WHERE sent_at IS NULL AND (lease_until IS NULL OR lease_until<=clock_timestamp())
                    ORDER BY created_at,event_id LIMIT 1 FOR UPDATE SKIP LOCKED
                )
                UPDATE payment.outbox o SET generation=generation+1,
                    lease_until=clock_timestamp()+? * interval '1 second'
                FROM candidate c WHERE o.event_id=c.event_id RETURNING o.*
                """, (rs, row) -> {
            var operation = Operation.newBuilder().setPurchaseId(rs.getString("purchase_id"))
                    .setAttemptId(rs.getString("attempt_id")).setAmount(rs.getLong("amount"))
                    .setCurrency(rs.getString("currency"));
            if (rs.getString("refund_id") != null) {
                operation.setRefundId(rs.getString("refund_id")).setShopId(rs.getLong("shop_id"));
            }
            var outcome = Outcome.newBuilder().setOperation(operation)
                    .setStatus(Status.valueOf(rs.getString("event_type"))).build();
            return new Lease(rs.getObject("event_id", UUID.class), rs.getLong("generation"), outcome);
        }, leaseSeconds).stream().findFirst().orElse(null);
    }
}
