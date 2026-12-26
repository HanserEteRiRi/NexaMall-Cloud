package com.nexamall.identity;

import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import com.nexamall.access.ServiceTls;
import com.nexamall.identity.v1.BuyerOnlineGrpc;
import com.nexamall.identity.v1.OnlineReply;
import com.nexamall.identity.v1.OnlineRequest;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.netty.shaded.io.netty.handler.ssl.ClientAuth;
import io.grpc.netty.shaded.io.netty.handler.ssl.SslContextBuilder;
import io.grpc.netty.shaded.io.netty.handler.ssl.SslProvider;
import io.grpc.stub.StreamObserver;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "nm.tls.dir")
final class OnlineGrpc implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(OnlineGrpc.class);
    private final Server server;

    OnlineGrpc(Devices devices, @Value("${nm.tls.dir}") String directory,
               @Value("${nm.grpc.port:0}") int port) throws Exception {
        Path path = Path.of(directory);
        var keys = SslContextBuilder.forServer(ServiceTls.keys(path, "identity"));
        var tls = GrpcSslContexts.configure(keys, SslProvider.JDK)
                .trustManager(ServiceTls.trust(path, "trade"))
                .clientAuth(ClientAuth.REQUIRE).build();
        server = NettyServerBuilder.forAddress(new InetSocketAddress(com.nexamall.access.PcNetwork.current().bind(), port))
                .sslContext(tls).maxInboundMessageSize(16384)
                .addService(new Checks(devices)).build().start();
        LOG.info("online-ready port={}", server.getPort());
    }

    @Override
    public void close() {
        server.shutdownNow();
    }

    private static final class Checks extends BuyerOnlineGrpc.BuyerOnlineImplBase {
        private final Devices devices;
        private final AtomicLong calls = new AtomicLong();

        Checks(Devices devices) {
            this.devices = devices;
        }

        @Override
        public void check(OnlineRequest input, StreamObserver<OnlineReply> output) {
            long start = System.nanoTime();
            long count = calls.incrementAndGet();
            UUID id;
            try {
                id = UUID.fromString(input.getRequestId());
                if (!id.toString().equalsIgnoreCase(input.getRequestId()) || input.getAccessToken().isBlank()) {
                    throw new IllegalArgumentException();
                }
            } catch (IllegalArgumentException malformed) {
                output.onError(Status.INVALID_ARGUMENT.asRuntimeException());
                return;
            }
            boolean active;
            try {
                active = devices.online("buyer", input.getAccessToken());
            } catch (RuntimeException unavailable) {
                recordCheck(id, count, start, "unavailable");
                output.onError(Status.UNAVAILABLE.asRuntimeException());
                return;
            }
            recordCheck(id, count, start, active ? "active" : "denied");
            output.onNext(OnlineReply.newBuilder().setActive(active).build());
            output.onCompleted();
        }

        private static void recordCheck(UUID id, long count, long start, String result) {
            LOG.info("online-check request={} count={} result={} elapsedUs={}",
                    id, count, result, TimeUnit.NANOSECONDS.toMicros(System.nanoTime() - start));
        }
    }
}
