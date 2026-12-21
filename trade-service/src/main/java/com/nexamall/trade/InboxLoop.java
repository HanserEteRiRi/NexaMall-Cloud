package com.nexamall.trade;

import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;

import org.apache.kafka.clients.consumer.ConsumerRebalanceListener;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.Deserializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

// Poll, apply, commit, partition callbacks and close all run on this thread.
// On an ambiguous commit or failed handler, rejoin from the last committed offset.
final class InboxLoop<V> implements Runnable, ConsumerRebalanceListener {
    private static final Logger LOG = LoggerFactory.getLogger(InboxLoop.class);
    private final String topic;
    private final String group;
    private final String broker;
    private final Supplier<Deserializer<V>> values;
    private final Consumer<ConsumerRecord<String, V>> apply;
    private volatile boolean stopping;

    InboxLoop(String topic, String group, String broker, Supplier<Deserializer<V>> values,
              Consumer<ConsumerRecord<String, V>> apply) {
        this.topic = topic;
        this.group = group;
        this.broker = broker;
        this.values = values;
        this.apply = apply;
    }

    void stop() {
        stopping = true;
    }

    @Override
    public void run() {
        long delay = 250;
        while (!stopping) {
            try {
                consume();
                delay = 250;
            } catch (RuntimeException failure) {
                LOG.warn("inbox-rejoin group={} failure={}", group, failure.getClass().getSimpleName());
            }
            if (!stopping) {
                try {
                    TimeUnit.MILLISECONDS.sleep(delay);
                    delay = Math.min(5000, delay * 2);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    private void consume() {
        var client = new KafkaConsumer<String, V>(Map.of(
                "bootstrap.servers", broker, "group.id", group, "enable.auto.commit", false,
                "group.protocol", "classic", "session.timeout.ms", 12000, "heartbeat.interval.ms", 3000,
                "max.poll.records", 1, "auto.offset.reset", "earliest"),
                new StringDeserializer(), values.get());
        try {
            client.subscribe(List.of(topic), this);
            while (!stopping) {
                for (var record : client.poll(Duration.ofMillis(500))) {
                    if (stopping) break;
                    apply.accept(record);
                    var partition = new TopicPartition(topic, record.partition());
                    client.commitSync(Map.of(partition, new OffsetAndMetadata(record.offset() + 1)),
                            Duration.ofSeconds(3));
                }
            }
        } finally {
            client.close(Duration.ofSeconds(2));
        }
    }

    @Override
    public void onPartitionsRevoked(Collection<TopicPartition> partitions) {
        LOG.info("inbox-revoked group={} partitions={}", group, partitions);
    }

    @Override
    public void onPartitionsAssigned(Collection<TopicPartition> partitions) {
        LOG.info("inbox-assigned group={} partitions={}", group, partitions);
    }
}
