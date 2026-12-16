package com.nexamall.payment;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import com.nexamall.payment.v1.Operation;
import com.nexamall.payment.v1.Outcome;
import com.nexamall.payment.v1.ResultEvent;
import com.nexamall.payment.v1.Status;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
@Profile("local")
@ConditionalOnProperty(name = "payment.action", havingValue = "publish")
record PaymentPublisher(JdbcTemplate db, @Value("${payment.kafka}") String broker,
                        @Value("${payment.count:10}") int limit,
                        @Value("${payment.pause:}") String pause) implements CommandLineRunner {
    private static final Logger LOG = LoggerFactory.getLogger(PaymentPublisher.class);
    private static final String TOPIC = "payment.results.v1";

    private record Lease(UUID id, long generation, Outcome outcome) {}

    @Override
    public void run(String... args) throws Exception {
        try (var producer = new KafkaProducer<String, byte[]>(Map.of(
                "bootstrap.servers", broker, "acks", "all", "enable.idempotence", true,
                "max.block.ms", 10000, "request.timeout.ms", 10000, "delivery.timeout.ms", 20000),
                new StringSerializer(), new ByteArraySerializer())) {
            for (int i = 0; i < limit; i++) {
                var lease = claim();
                if (lease == null) return;
                var event = ResultEvent.newBuilder().setEventId(lease.id().toString())
                        .setOutcome(lease.outcome()).build();
                String key = lease.outcome().getOperation().getPurchaseId();
                LOG.info("payment-publish event_id={} purchase={} generation={}", lease.id(), key, lease.generation());
                // Ambiguous send failures leave the lease to expire. A retry uses the original event ID.
                var ack = producer.send(new ProducerRecord<>(TOPIC, key, event.toByteArray()))
                        .get(25, TimeUnit.SECONDS);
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
                LOG.info("payment-published event_id={} applied={}", lease.id(), applied);
            }
        }
    }

    private Lease claim() {
        return db.query("""
                WITH candidate AS (
                    SELECT event_id FROM payment.outbox
                    WHERE sent_at IS NULL AND (lease_until IS NULL OR lease_until<=clock_timestamp())
                    ORDER BY created_at,event_id LIMIT 1 FOR UPDATE SKIP LOCKED
                )
                UPDATE payment.outbox o SET generation=generation+1,
                    lease_until=clock_timestamp()+interval '45 seconds'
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
        }).stream().findFirst().orElse(null);
    }
}
