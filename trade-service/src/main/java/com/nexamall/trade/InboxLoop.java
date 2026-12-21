package com.nexamall.trade;

import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;

import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.Tags;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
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
    private volatile double lag = Double.NaN;
    private volatile boolean trackLag;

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
        try {
            if (Metrics.globalRegistry.getRegistries().stream().anyMatch(PrometheusMeterRegistry.class::isInstance)) {
                Metrics.gauge("nm.kafka.lag.records", Tags.of("group", group, "topic", topic), this, loop -> loop.lag);
                trackLag = true;
            }
        } catch (RuntimeException ignored) {
            // The gauge is optional. No scraper ever calls the consumer.
        }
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
                var records = client.poll(Duration.ofMillis(500));
                sampleLag(client, records.count());
                for (var record : records) {
                    if (stopping) break;
                    apply.accept(record);
                    var partition = new TopicPartition(topic, record.partition());
                    KafkaMetrics.commit(group, () -> client.commitSync(
                            Map.of(partition, new OffsetAndMetadata(record.offset() + 1)), Duration.ofSeconds(3)));
                    sampleLag(client, 0);
                }
            }
        } finally {
            lag = Double.NaN;
            client.close(Duration.ofSeconds(2));
        }
    }

    // currentLag is relative to the consumer position, which poll already advanced.
    // Add back the single in-flight record until its commit succeeds.
    private void sampleLag(KafkaConsumer<String, V> client, int pending) {
        if (!trackLag) return;
        try {
            var assigned = client.assignment();
            long sum = pending;
            for (var partition : assigned) {
                var remaining = client.currentLag(partition);
                if (remaining.isEmpty()) {
                    lag = Double.NaN;
                    return;
                }
                sum += Math.max(0L, remaining.getAsLong());
            }
            lag = assigned.isEmpty() ? Double.NaN : sum;
        } catch (RuntimeException ignored) {
            lag = Double.NaN;
        }
    }

    @Override
    public void onPartitionsRevoked(Collection<TopicPartition> partitions) {
        lag = Double.NaN;
        KafkaMetrics.count("rebalances", "group", group, "revoked");
        LOG.info("inbox-revoked group={} partitions={}", group, partitions);
    }

    @Override
    public void onPartitionsLost(Collection<TopicPartition> partitions) {
        lag = Double.NaN;
        KafkaMetrics.count("rebalances", "group", group, "lost");
        LOG.info("inbox-lost group={} partitions={}", group, partitions);
    }

    @Override
    public void onPartitionsAssigned(Collection<TopicPartition> partitions) {
        lag = Double.NaN;
        KafkaMetrics.count("rebalances", "group", group, "assigned");
        LOG.info("inbox-assigned group={} partitions={}", group, partitions);
    }
}
