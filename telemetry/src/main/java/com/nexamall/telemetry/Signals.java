package com.nexamall.telemetry;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;

import io.micrometer.core.instrument.Metrics;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.logs.Severity;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.SpanId;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceId;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.context.Scope;
import io.opentelemetry.exporter.otlp.http.logs.OtlpHttpLogRecordExporter;
import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.logs.SdkLoggerProvider;
import io.opentelemetry.sdk.logs.export.BatchLogRecordProcessor;
import io.opentelemetry.sdk.resources.Resource;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor;
import org.apache.kafka.common.header.Headers;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** One SDK per isolated service JVM. Business identifiers are trace/log attributes only. */
public final class Signals implements AutoCloseable {
    private static final Signals NONE = new Signals(null, null);
    private static volatile Sink sink;
    private record Sink(OpenTelemetrySdk sdk, String service, DataSource db) {}

    private final Span span;
    private final Scope scope;
    private final Map<String, String> fields = new HashMap<>();

    private Signals(Span span, Scope scope) {
        this.span = span;
        this.scope = scope;
    }

    static AutoCloseable start(String service, String role, String instance, DataSource db, boolean tracing) {
        if (tracing) {
            String base = "http://collector.observe.svc.cluster.local:4318/v1/";
            var resource = Resource.create(Attributes.builder().put("service.name", service)
                    .put("nm.role", role).put("nm.instance", instance).build());
            Duration timeout = Duration.ofSeconds(2);
            var spans = OtlpHttpSpanExporter.builder().setEndpoint(base + "traces").setTimeout(timeout).build();
            var logs = OtlpHttpLogRecordExporter.builder().setEndpoint(base + "logs").setTimeout(timeout).build();
            var sdk = OpenTelemetrySdk.builder()
                    .setTracerProvider(SdkTracerProvider.builder().setResource(resource)
                            .addSpanProcessor(BatchSpanProcessor.builder(spans).setMaxQueueSize(512)
                                    .setMaxExportBatchSize(64).setScheduleDelay(Duration.ofMillis(500)).build()).build())
                    .setLoggerProvider(SdkLoggerProvider.builder().setResource(resource)
                            .addLogRecordProcessor(BatchLogRecordProcessor.builder(logs).setMaxQueueSize(512)
                                    .setMaxExportBatchSize(64).setScheduleDelay(Duration.ofMillis(500)).build()).build())
                    .buildAndRegisterGlobal();
            sink = new Sink(sdk, service, db);
        }
        return () -> {
            Sink current = sink;
            sink = null;
            if (current != null) current.sdk.shutdown();
        };
    }

    public static boolean enabled() {
        return sink != null;
    }

    public static String parent() {
        if (!enabled()) return null;
        var context = Span.current().getSpanContext();
        return context.isValid() ? "00-" + context.getTraceId() + "-" + context.getSpanId() + "-01" : null;
    }

    private static SpanContext parse(String value) {
        if (value == null || !value.matches("00-[0-9a-f]{32}-[0-9a-f]{16}-0[01]")) return SpanContext.getInvalid();
        String trace = value.substring(3, 35);
        String id = value.substring(36, 52);
        if (!TraceId.isValid(trace) || !SpanId.isValid(id)) return SpanContext.getInvalid();
        return SpanContext.createFromRemoteParent(trace, id,
                value.endsWith("1") ? TraceFlags.getSampled() : TraceFlags.getDefault(), TraceState.getDefault());
    }

    // Called outside the local business transaction. Missing context is valid on legacy orders.
    private static SpanContext saved(Sink current, String id) {
        if (id == null || TransactionSynchronizationManager.isActualTransactionActive()) return SpanContext.getInvalid();
        boolean payment = current.service.equals("payment");
        if (!payment && !current.service.equals("trade")) return SpanContext.getInvalid();
        String sql = payment ? "SELECT origin_context FROM payment.orders WHERE purchase_id=?"
                : "SELECT origin_context FROM trade.purchase WHERE id=?";
        try (var connection = current.db.getConnection(); var query = connection.prepareStatement(sql)) {
            query.setQueryTimeout(1);
            query.setObject(1, payment ? id : UUID.fromString(id));
            try (var rs = query.executeQuery()) {
                if (rs.next()) return parse(rs.getString(1));
            }
        } catch (java.sql.SQLException | RuntimeException ignored) {
            // Never turn a missing link into a retry of business work.
        }
        return SpanContext.getInvalid();
    }

    public static Signals open(String name, String purchase) {
        return begin(name, purchase, null);
    }

    public static Signals consume(String name, String purchase, Headers headers) {
        try {
            var header = headers.lastHeader("traceparent");
            return begin(name, purchase, header == null || header.value() == null || header.value().length != 55
                    ? null : new String(header.value(), StandardCharsets.US_ASCII));
        } catch (RuntimeException ignored) {
            return NONE;
        }
    }

    private static Signals begin(String name, String purchase, String message) {
        Sink current = sink;
        if (current == null) return NONE;
        try {
            SpanKind kind = name.startsWith("http.") ? SpanKind.SERVER : name.startsWith("outbox.")
                    ? SpanKind.PRODUCER : name.startsWith("inbox.") ? SpanKind.CONSUMER : SpanKind.INTERNAL;
            var builder = current.sdk.getTracer("nexamall").spanBuilder(name).setSpanKind(kind);
            var original = saved(current, purchase);
            var publisher = parse(message);
            if (original.isValid()) builder.addLink(original);
            if (publisher.isValid()) builder.addLink(publisher);
            var span = builder.startSpan();
            var signals = new Signals(span, span.makeCurrent());
            signals.purchase(purchase);
            return signals;
        } catch (RuntimeException ignored) {
            return NONE;
        }
    }

    public void inject(Headers headers) {
        if (span == null) return;
        try {
            String value = parent();
            if (value != null) headers.remove("traceparent").add("traceparent", value.getBytes(StandardCharsets.US_ASCII));
        } catch (RuntimeException ignored) {
            // Message delivery remains independent of the exporter.
        }
    }

    public void purchase(String id) { identifier("purchase_id", id); }
    public void event(String id) { identifier("event_id", id); }
    public void refund(String id) { identifier("refund_id", id); }
    public void line(String id) { identifier("refund_line_id", id); }

    private void identifier(String key, String id) {
        if (span != null && id != null && id.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")) {
            fields.put(key, id);
            safely(() -> span.setAttribute(key, id));
        }
    }

    public void generation(long number) {
        if (span != null) {
            fields.put("generation", Long.toString(number));
            safely(() -> span.setAttribute("generation", number));
        }
    }

    public void log(String event) {
        Sink current = sink;
        if (span == null || current == null) return;
        try {
            var record = current.sdk.getLogsBridge().get("nexamall").logRecordBuilder()
                    .setSeverity(Severity.INFO).setBody(event);
            fields.forEach(record::setAttribute);
            record.emit();
        } catch (RuntimeException ignored) {
            // Best effort only. No synchronous export on the request thread.
        }
    }

    public void failure(String reason) {
        if (span != null) safely(() -> span.setStatus(StatusCode.ERROR, reason));
    }

    private static void safely(Runnable action) {
        try {
            action.run();
        } catch (RuntimeException ignored) {
            // Attributes must never change a business result.
        }
    }

    @Override
    public void close() {
        if (span == null) return;
        try {
            scope.close();
            span.end();
        } catch (RuntimeException ignored) {
            // Exporter failures cannot change the transport result.
        }
    }

    public static void count(String action) {
        try {
            Metrics.counter("nm.business", "operation", action).increment();
        } catch (RuntimeException ignored) {
            // Counters are advisory. The ledger remains authoritative.
        }
    }

    public static void committed(String action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    count(action);
                }
            });
        }
    }
}
