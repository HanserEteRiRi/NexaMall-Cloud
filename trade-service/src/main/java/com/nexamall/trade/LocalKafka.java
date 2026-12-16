package com.nexamall.trade;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Component
@Profile("local")
record LocalKafka(WorkMapper work, NoticeMapper notices, NoticeInbox inbox, LocalCheckpoint checkpoint,
                  @Value("${trade.kafka:127.0.0.1:9092}") String broker) {
    private static final Logger LOG = LoggerFactory.getLogger(LocalKafka.class);
    private static final String TOPIC = "trade.awaiting-payment.v1";

    void publish(int limit) {
        work.expireExhausted("PUBLISH");
        try (var producer = new KafkaProducer<String, String>(Map.of(
                "bootstrap.servers", broker, "acks", "all", "enable.idempotence", true,
                "max.block.ms", 10000, "request.timeout.ms", 10000, "delivery.timeout.ms", 20000),
                new StringSerializer(), new StringSerializer())) {
            for (int i = 0; i < limit; i++) {
                var lease = work.claim("PUBLISH");
                if (lease == null) {
                    return;
                }
                try {
                    var event = notices.event(lease.purchaseId());
                    var message = new ProducerRecord<>(TOPIC, event.purchaseId().toString(), event.encode());
                    var ack = producer.send(message).get(25, TimeUnit.SECONDS);
                    LOG.info("publish-ack purchase={} event={} generation={} partition={} offset={}",
                            event.purchaseId(), event.eventId(), lease.generation(), ack.partition(), ack.offset());
                    checkpoint.reach("ack");
                    LOG.info("published event={} applied={}", event.eventId(), work.published(lease));
                } catch (Exception failure) {
                    if (failure instanceof InterruptedException) {
                        Thread.currentThread().interrupt();
                    }
                    work.fail(lease, failure.getClass().getSimpleName());
                    throw new IllegalStateException("Publish failed for " + lease, failure);
                }
            }
        }
    }

    void consume(int count) {
        try (var consumer = new KafkaConsumer<String, String>(Map.of(
                "bootstrap.servers", broker, "group.id", "payment-notice-v1", "enable.auto.commit", false,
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
                    String result = inbox.receive(record);
                    LOG.info("notice-result={} partition={} offset={}", result, record.partition(), record.offset());
                    checkpoint.reach("inbox");
                    consumer.commitSync(Map.of(new org.apache.kafka.common.TopicPartition(TOPIC, record.partition()),
                            new org.apache.kafka.clients.consumer.OffsetAndMetadata(record.offset() + 1)));
                    handled++;
                }
            }
        }
    }
}
