package com.nexamall.trade;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import com.nexamall.telemetry.Signals;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.core.env.Environment;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Component
@Profile("local")
final class LocalKafka implements DisposableBean {
    private static final Logger LOG = LoggerFactory.getLogger(LocalKafka.class);
    private static final String TOPIC = "trade.awaiting-payment.v1";
    private static final String GROUP = "payment-notice-v1";
    private final WorkMapper work;
    private final NoticeMapper notices;
    private final NoticeInbox inbox;
    private final LocalCheckpoint checkpoint;
    private final String broker;
    private final int leaseSeconds;
    private KafkaProducer<String, String> producer;
    private boolean closed;

    LocalKafka(WorkMapper work, NoticeMapper notices, NoticeInbox inbox, LocalCheckpoint checkpoint, Environment env) {
        this.work = work;
        this.notices = notices;
        this.inbox = inbox;
        this.checkpoint = checkpoint;
        broker = env.getProperty("trade.kafka", "127.0.0.1:9092");
        leaseSeconds = "worker".equals(env.getProperty("trade.role"))
                ? env.getProperty("trade.worker.lease-seconds", Integer.class, 60) : 60;
        if (leaseSeconds <= 0) throw new IllegalArgumentException("Expected positive lease duration");
    }

    // The producer is thread-safe. An idle worker or an unrelated command needs no connection.
    private synchronized KafkaProducer<String, String> producer() {
        if (closed) throw new IllegalStateException("Publisher stopped");
        if (producer == null) {
            producer = new KafkaProducer<>(Map.of(
                    "bootstrap.servers", broker, "acks", "all", "enable.idempotence", true,
                    "max.block.ms", 10000, "request.timeout.ms", 10000, "delivery.timeout.ms", 20000),
                    new StringSerializer(), new StringSerializer());
        }
        return producer;
    }

    @Override
    public synchronized void destroy() {
        closed = true;
        if (producer != null) producer.close(Duration.ofSeconds(5));
    }

    void publish(int limit) {
        work.expireExhausted("PUBLISH");
        for (int i = 0; i < limit; i++) {
            var lease = work.claimFor("PUBLISH", leaseSeconds);
            if (lease == null) {
                return;
            }
            try {
                var event = notices.event(lease.purchaseId());
                var message = new ProducerRecord<>(TOPIC, event.purchaseId().toString(), event.encode());
                try (var s = Signals.open("outbox.publish", event.purchaseId().toString())) {
                    s.event(event.eventId().toString());
                    s.generation(lease.generation());
                    s.inject(message.headers());
                    send(lease, event, message, s);
                }
            } catch (Exception failure) {
                if (failure instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                work.fail(lease, failure.getClass().getSimpleName());
                throw new IllegalStateException("Publish failed for " + lease, failure);
            }
        }
    }

    private void send(WorkMapper.Lease lease, PaymentEvent event, ProducerRecord<String, String> message,
                      Signals s) throws Exception {
        KafkaMetrics.count("publish", "topic", TOPIC, "attempt");
        if (lease.generation() > 1) KafkaMetrics.count("publish", "topic", TOPIC, "retry");
        try {
            var ack = producer().send(message).get(25, TimeUnit.SECONDS);
            KafkaMetrics.count("publish", "topic", TOPIC, "ack");
            s.log("outbox.ack");
            LOG.info("publish-ack purchase={} event={} generation={} partition={} offset={}",
                    event.purchaseId(), event.eventId(), lease.generation(), ack.partition(), ack.offset());
            checkpoint.reach("ack");
            int applied = work.published(lease);
            KafkaMetrics.count("publish", "topic", TOPIC, applied == 1 ? "sent" : "stale");
            s.log(applied == 1 ? "outbox.sent" : "outbox.stale");
            LOG.info("published event={} applied={}", event.eventId(), applied);
        } catch (Exception failure) {
            KafkaMetrics.count("publish", "topic", TOPIC, "error");
            s.failure("PUBLISH_ERROR");
            throw failure;
        }
    }

    void receive(ConsumerRecord<String, String> record) {
        String result = KafkaMetrics.receive(record, s -> {
            String outcome = inbox.receive(record);
            // NoticeInbox validates the v1 UUID prefix before returning any non-INVALID result.
            String value = record.value();
            if (!"INVALID".equals(outcome) && value != null && value.length() >= 36) {
                s.event(value.substring(0, 36));
            }
            return outcome;
        });
        LOG.info("notice-result={} partition={} offset={}", result, record.partition(), record.offset());
        checkpoint.reach("inbox");
    }

    void consume(int count) {
        try (var consumer = new KafkaConsumer<String, String>(Map.of(
                "bootstrap.servers", broker, "group.id", GROUP, "enable.auto.commit", false,
                "group.protocol", "classic", "session.timeout.ms", 12000, "heartbeat.interval.ms", 3000,
                "max.poll.records", 1, "auto.offset.reset", "earliest"),
                new StringDeserializer(), new StringDeserializer())) {
            consumer.subscribe(List.of(TOPIC));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(90);
            int handled = 0;
            while (handled < count) {
                if (System.nanoTime() > deadline) {
                    throw new IllegalStateException("Received " + handled + " of " + count);
                }
                for (var record : consumer.poll(Duration.ofSeconds(1))) {
                    receive(record);
                    KafkaMetrics.commit(GROUP, () -> consumer.commitSync(Map.of(
                            new org.apache.kafka.common.TopicPartition(TOPIC, record.partition()),
                            new org.apache.kafka.clients.consumer.OffsetAndMetadata(record.offset() + 1))));
                    handled++;
                }
            }
        }
    }
}
