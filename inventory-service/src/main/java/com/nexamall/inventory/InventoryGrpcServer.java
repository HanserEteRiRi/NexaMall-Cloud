package com.nexamall.inventory;

import java.io.IOException;
import java.net.InetSocketAddress;

import com.nexamall.telemetry.Calls;
import com.nexamall.telemetry.RpcTracing;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "inventory.grpc.mode")
class InventoryGrpcServer implements ServerInterceptor {
    private static final Logger LOG = LoggerFactory.getLogger(InventoryGrpcServer.class);
    private static final Metadata.Key<String> TRACE = Metadata.Key.of("x-correlation-id", Metadata.ASCII_STRING_MARSHALLER);

    @Bean(destroyMethod = "shutdownNow")
    Server inventoryServer(InventoryGrpcAdapter adapter, @Value("${inventory.grpc.mode}") String mode,
                           @Value("${inventory.grpc.port:9090}") int port,
                           @Value("${nm.metrics.enabled:false}") boolean metrics) throws IOException {
        String address = switch (mode) {
            case "local" -> "127.0.0.1";
            case "container" -> "0.0.0.0";
            default -> throw new IllegalArgumentException("Expected local or container gRPC mode");
        };
        var builder = NettyServerBuilder.forAddress(new InetSocketAddress(address, port))
                .addService(adapter).intercept(this).intercept(RpcTracing.INSTANCE);
        if (metrics) builder.addStreamTracerFactory(Calls.grpc());
        var server = builder.build().start();
        LOG.info("inventory-listener pid={} address={} port={}", ProcessHandle.current().pid(), address, server.getPort());
        return server;
    }

    @Override
    public <Q, S> ServerCall.Listener<Q> interceptCall(
            ServerCall<Q, S> call, Metadata headers, ServerCallHandler<Q, S> next) {
        LOG.info("inventory-rpc trace={} method={} deadline={}", headers.get(TRACE),
                call.getMethodDescriptor().getBareMethodName(), io.grpc.Context.current().getDeadline());
        return next.startCall(call, headers);
    }
}
