package com.nexamall.telemetry;

import java.util.Set;
import java.util.concurrent.TimeUnit;

import com.sun.net.httpserver.HttpHandler;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.ServerStreamTracer;
import io.grpc.Status;
import io.micrometer.core.instrument.Metrics;

/** Server-side timing. Only allowlisted operations and transport outcomes are labels. */
public final class Calls {
    private static final Set<String> RPC = Set.of(
            "Reserve", "Find", "Confirm", "Release", "Cancel", "Restock",
            "Query", "Open", "Close", "Decide", "SendNotice", "Refund", "QueryRefund", "DecideRefund",
            "Probe", "Start", "Observe", "Expire");

    private Calls() {}

    public static ServerStreamTracer.Factory grpc() {
        return new ServerStreamTracer.Factory() {
            @Override
            public ServerStreamTracer newServerStreamTracer(String fullMethodName, Metadata headers) {
                String bare = MethodDescriptor.extractBareMethodName(fullMethodName);
                String method = bare != null && RPC.contains(bare) ? bare : "other";
                return new ServerStreamTracer() {
                    private final long start = System.nanoTime();

                    @Override
                    public void streamClosed(Status status) {
                        finish("grpc", method, status.getCode().name(), start);
                    }
                };
            }
        };
    }

    public static HttpHandler http(HttpHandler handler) {
        return exchange -> {
            long start = System.nanoTime();
            String path = exchange.getRequestURI().getRawPath();
            String method = switch (path) {
                case "/submit", "/query", "/pay", "/refund", "/probe", "/live", "/ready" -> path.substring(1);
                case null, default -> "other";
            };
            try {
                handler.handle(exchange);
            } finally {
                int code = exchange.getResponseCode();
                String status = switch (code) {
                    case -1 -> "IO_ERROR";
                    case 200, 400, 404, 405, 409, 413, 415, 500, 503 -> Integer.toString(code);
                    default -> "other";
                };
                finish("http", method, status, start);
            }
        };
    }

    private static void finish(String protocol, String method, String status, long start) {
        long elapsed = System.nanoTime() - start;
        try {
            Metrics.timer("nm.calls", "protocol", protocol, "method", method, "status", status)
                    .record(elapsed, TimeUnit.NANOSECONDS);
        } catch (RuntimeException ignored) {
            // A registry failure must not change the transport outcome.
        }
    }
}
