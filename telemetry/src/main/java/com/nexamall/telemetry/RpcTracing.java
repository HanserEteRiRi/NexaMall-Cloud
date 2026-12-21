package com.nexamall.telemetry;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientCall;
import io.grpc.ClientInterceptor;
import io.grpc.ForwardingClientCall.SimpleForwardingClientCall;
import io.grpc.ForwardingClientCallListener.SimpleForwardingClientCallListener;
import io.grpc.ForwardingServerCall.SimpleForwardingServerCall;
import io.grpc.ForwardingServerCallListener.SimpleForwardingServerCallListener;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.propagation.TextMapGetter;

/** Install at channel/server creation. Resolve the SDK only when an enabled call starts. */
public final class RpcTracing implements ClientInterceptor, ServerInterceptor {
    public static final RpcTracing INSTANCE = new RpcTracing();

    private RpcTracing() {}

    private static final TextMapGetter<Metadata> GETTER = new TextMapGetter<>() {
        @Override
        public Iterable<String> keys(Metadata headers) {
            return List.of("traceparent", "tracestate");
        }

        @Override
        public String get(Metadata headers, String key) {
            return headers.get(Metadata.Key.of(key, Metadata.ASCII_STRING_MARSHALLER));
        }
    };

    private static final class Trace {
        private final Span span;
        private final Context context;
        private final AtomicBoolean ended = new AtomicBoolean();

        Trace(Context parent, MethodDescriptor<?, ?> method, SpanKind kind) {
            span = GlobalOpenTelemetry.getTracer("nexamall").spanBuilder(method.getFullMethodName())
                    .setParent(parent).setSpanKind(kind)
                    .setAttribute("rpc.system", "grpc")
                    .setAttribute("rpc.service", method.getServiceName())
                    .setAttribute("rpc.method", method.getBareMethodName()).startSpan();
            context = parent.with(span);
        }

        void finish(Status status) {
            if (!ended.compareAndSet(false, true)) return;
            span.setAttribute("rpc.grpc.status_code", (long) status.getCode().value());
            if (!status.isOk()) span.setStatus(StatusCode.ERROR);
            span.end();
        }

        void run(Runnable action) {
            try (var ignored = context.makeCurrent()) {
                action.run();
            } catch (RuntimeException | Error failure) {
                finish(Status.fromThrowable(failure));
                throw failure;
            }
        }
    }

    @Override
    public <Q, S> ClientCall<Q, S> interceptCall(MethodDescriptor<Q, S> method, CallOptions options, Channel next) {
        if (!Signals.enabled()) return next.newCall(method, options);
        Context parent = Context.current();
        return new SimpleForwardingClientCall<>(next.newCall(method, options)) {
            @Override
            public void start(ClientCall.Listener<S> listener, Metadata headers) {
                var trace = new Trace(parent, method, SpanKind.CLIENT);
                trace.run(() -> {
                    var propagator = W3CTraceContextPropagator.getInstance();
                    for (String key : propagator.fields()) {
                        headers.discardAll(Metadata.Key.of(key, Metadata.ASCII_STRING_MARSHALLER));
                    }
                    propagator.inject(trace.context, headers, (carrier, key, value) ->
                            carrier.put(Metadata.Key.of(key, Metadata.ASCII_STRING_MARSHALLER), value));
                    super.start(new SimpleForwardingClientCallListener<>(listener) {
                        @Override
                        public void onClose(Status status, Metadata trailers) {
                            trace.finish(status);
                            try (var ignored = parent.makeCurrent()) {
                                super.onClose(status, trailers);
                            }
                        }
                    }, headers);
                });
            }
        };
    }

    @Override
    public <Q, S> ServerCall.Listener<Q> interceptCall(
            ServerCall<Q, S> call, Metadata headers, ServerCallHandler<Q, S> next) {
        if (!Signals.enabled()) return next.startCall(call, headers);
        Context parent = W3CTraceContextPropagator.getInstance().extract(Context.root(), headers, GETTER);
        var trace = new Trace(parent, call.getMethodDescriptor(), SpanKind.SERVER);
        var wrapped = new SimpleForwardingServerCall<>(call) {
            @Override
            public void close(Status status, Metadata trailers) {
                super.close(status, trailers);
                trace.finish(status);
            }
        };
        ServerCall.Listener<Q> listener;
        try (var ignored = trace.context.makeCurrent()) {
            listener = next.startCall(wrapped, headers);
        } catch (RuntimeException | Error failure) {
            trace.finish(Status.fromThrowable(failure));
            throw failure;
        }
        // gRPC may deliver each callback on a different executor thread.
        return new SimpleForwardingServerCallListener<>(listener) {
            @Override
            public void onMessage(Q message) {
                trace.run(() -> super.onMessage(message));
            }

            @Override
            public void onHalfClose() {
                trace.run(super::onHalfClose);
            }

            @Override
            public void onReady() {
                trace.run(super::onReady);
            }

            @Override
            public void onCancel() {
                var deadline = io.grpc.Context.current().getDeadline();
                try {
                    trace.run(super::onCancel);
                } finally {
                    trace.finish(deadline != null && deadline.isExpired() ? Status.DEADLINE_EXCEEDED : Status.CANCELLED);
                }
            }

            @Override
            public void onComplete() {
                trace.run(super::onComplete);
                trace.finish(Status.OK);
            }
        };
    }
}
