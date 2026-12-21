package com.nexamall.trade;

import java.util.function.Function;

import com.nexamall.telemetry.Signals;
import io.micrometer.core.instrument.Metrics;
import org.apache.kafka.clients.consumer.ConsumerRecord;

final class KafkaMetrics {
    private KafkaMetrics() {}

    static void count(String name, String tag, String value, String result) {
        try {
            Metrics.counter("nm.kafka." + name, tag, value, "result", result).increment();
        } catch (RuntimeException ignored) {
            // Registry failures must never cause a retry or an offset change.
        }
    }

    static String receive(ConsumerRecord<String, ?> record, Function<Signals, String> handler) {
        try (var s = Signals.consume("inbox.receive", record.key(), record.headers())) {
            String result;
            try {
                result = handler.apply(s);
            } catch (RuntimeException failure) {
                count("inbox", "topic", record.topic(), "error");
                s.failure("INBOX_ERROR");
                throw failure;
            }
            // The handler has returned from the transaction. Offset commit is still pending.
            String outcome = switch (result) {
                case "APPLIED" -> "applied";
                case "DUPLICATE" -> "duplicate";
                case "REPLAY" -> "replay";
                default -> "isolated";
            };
            count("inbox", "topic", record.topic(), outcome);
            if ("isolated".equals(outcome)) s.failure("ISOLATED");
            s.log("inbox." + outcome);
            return result;
        }
    }

    static void commit(String group, Runnable operation) {
        try {
            operation.run();
        } catch (RuntimeException failure) {
            count("offset.commits", "group", group, "error");
            throw failure;
        }
        count("offset.commits", "group", group, "ok");
    }
}
