import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.ByteArraySerializer;

/** Bounded replay in the isolated D.6 lab only. No subscription, group join, or offset writes. */
public final class Replay {
    private static final String BROKER = "kafka.infra.svc.cluster.local:9092";
    private static final String TOPIC = "payment.results.v1";
    private static final int EACH = 20000;
    private static final List<TopicPartition> PARTITIONS = List.of(
            new TopicPartition(TOPIC, 0), new TopicPartition(TOPIC, 1), new TopicPartition(TOPIC, 2));

    private static void check(boolean valid) {
        if (!valid) throw new IllegalStateException("Unexpected payment event, partition, or offset");
    }

    private static long[] ends(KafkaConsumer<byte[], byte[]> reader) {
        check(reader.partitionsFor(TOPIC).size() == PARTITIONS.size());
        var end = reader.endOffsets(PARTITIONS);
        return PARTITIONS.stream().mapToLong(end::get).toArray();
    }

    private static void verifyStart(KafkaConsumer<byte[], byte[]> reader, long[] end, int round) {
        var commits = reader.committed(new HashSet<>(PARTITIONS));
        var starts = reader.beginningOffsets(PARTITIONS);
        int base = (round - 1) * EACH;
        check(Arrays.stream(end).filter(n -> n == base + 2).count() == 1);
        check(Arrays.stream(end).filter(n -> n == base).count() == 2);
        for (var tp : PARTITIONS) {
            var point = commits.get(tp);
            check(starts.get(tp) == 0 && (point == null ? 0 : point.offset()) == end[tp.partition()]);
            reader.seek(tp, 0L);
        }
    }

    private static List<ConsumerRecord<byte[], byte[]>> readSeeds(
            KafkaConsumer<byte[], byte[]> reader, long[] end, List<String> allowed) throws Exception {
        var seeds = new ArrayList<ConsumerRecord<byte[], byte[]>>();
        var digest = MessageDigest.getInstance("SHA-256");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(45);
        long[] seen = new long[3];
        long remaining = Arrays.stream(end).sum();
        while (remaining > 0) {
            check(System.nanoTime() < deadline);
            for (var record : reader.poll(Duration.ofMillis(500))) {
                int p = record.partition();
                check(record.offset() == seen[p]++ && record.offset() < end[p]);
                check(record.key() != null && record.key().length == 36 && record.value() != null);
                digest.update(record.key());
                String hash = HexFormat.of().formatHex(digest.digest(record.value()));
                // The only original records are PAID then REFUNDED in the same key partition.
                check(hash.equals(allowed.get((int) (record.offset() % 2))));
                if (end[p] % EACH == 2 && record.offset() < 2) seeds.add(record);
                remaining--;
            }
        }
        check(seeds.size() == 2 && Arrays.equals(seen, end) && Arrays.equals(ends(reader), end));
        return seeds;
    }

    private static void publish(List<ConsumerRecord<byte[], byte[]>> seeds, long[] before) throws Exception {
        try (var writer = new KafkaProducer<byte[], byte[]>(Map.of(
                "bootstrap.servers", BROKER, "acks", "all", "enable.idempotence", true,
                "max.block.ms", 10000, "delivery.timeout.ms", 20000, "request.timeout.ms", 10000,
                "buffer.memory", 8388608L), new ByteArraySerializer(), new ByteArraySerializer())) {
            for (int base = 0; base < EACH; base += 500) {
                List<Future<RecordMetadata>> batch = new ArrayList<>();
                for (int i = base; i < base + 500; i++) {
                    var seed = seeds.get(i % 2);
                    for (int p = 0; p < 3; p++) {
                        batch.add(writer.send(new ProducerRecord<>(TOPIC, p, null,
                                seed.key(), seed.value(), seed.headers())));
                    }
                }
                writer.flush();
                for (int i = 0; i < batch.size(); i++) {
                    var ack = batch.get(i).get(10, TimeUnit.SECONDS);
                    check(ack.partition() == i % 3 && ack.offset() == before[i % 3] + base + i / 3);
                }
            }
        }
    }

    public static void main(String[] args) throws Exception {
        check(args.length == 3 && (args[0].equals("1") || args[0].equals("2")));
        check(!args[1].equals(args[2]) && args[1].matches("[0-9a-f]{64}") && args[2].matches("[0-9a-f]{64}"));
        int round = Integer.parseInt(args[0]);
        try (var reader = new KafkaConsumer<byte[], byte[]>(Map.of(
                "bootstrap.servers", BROKER, "group.id", "trade-payment-results-v1",
                "enable.auto.commit", false, "auto.offset.reset", "none", "allow.auto.create.topics", false,
                "default.api.timeout.ms", 15000), new ByteArrayDeserializer(), new ByteArrayDeserializer())) {
            reader.assign(PARTITIONS);
            long[] before = ends(reader);
            verifyStart(reader, before, round);
            var seeds = readSeeds(reader, before, List.of(args[1], args[2]));
            long startMs = System.currentTimeMillis();
            long start = System.nanoTime();
            publish(seeds, before);
            long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            long finished = System.currentTimeMillis();
            long[] after = ends(reader);
            for (int p = 0; p < 3; p++) check(after[p] == before[p] + EACH);
            System.out.printf("""
                    REPLAY {"round":%d,"before":%s,"end":%s,"sent":60000,"per_partition":[20000,20000,20000],"started_ms":%d,"finished_ms":%d,"elapsed_ms":%d}
                    """, round, Arrays.toString(before), Arrays.toString(after), startMs, finished, elapsed);
        }
    }
}
