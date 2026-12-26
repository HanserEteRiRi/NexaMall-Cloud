package com.nexamall.identity;

import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import com.nexamall.access.ServiceTls;
import com.nexamall.identity.v1.MerchantOnlineGrpc;
import com.nexamall.identity.v1.MerchantOnlineRequest;
import com.nexamall.identity.v1.OnlineReply;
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
@ConditionalOnProperty(name = "nm.merchant.grpc.port")
final class MerchantGrpc implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(MerchantGrpc.class);
    private final Server server;

    MerchantGrpc(Devices devices, @Value("${nm.tls.dir}") String directory,
                 @Value("${nm.merchant.grpc.port}") int port) throws Exception {
        Path path = Path.of(directory);
        var keys = SslContextBuilder.forServer(ServiceTls.keys(path, "identity"));
        var tls = GrpcSslContexts.configure(keys, SslProvider.JDK)
                .trustManager(ServiceTls.trust(path, "merchant"))
                .clientAuth(ClientAuth.REQUIRE).build();
        server = NettyServerBuilder.forAddress(new InetSocketAddress(com.nexamall.access.PcNetwork.current().bind(), port))
                .sslContext(tls).maxInboundMessageSize(16384)
                .addService(new Checks(devices)).build().start();
    }

    @Override
    public void close() {
        server.shutdownNow();
    }

    private static final class Checks extends MerchantOnlineGrpc.MerchantOnlineImplBase {
        private final Devices devices;

        Checks(Devices devices) {
            this.devices = devices;
        }

        @Override
        public void check(MerchantOnlineRequest input, StreamObserver<OnlineReply> output) {
            long start = System.nanoTime();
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
            if (!"merchant".equals(input.getArea()) && !"platform".equals(input.getArea())) {
                recordCheck(id, start, "denied");
                output.onError(Status.PERMISSION_DENIED.asRuntimeException());
                return;
            }
            if (input.hasRecipientDigest() && (!"merchant".equals(input.getArea())
                    || !input.getRecipientDigest().matches("[a-f0-9]{64}"))) {
                output.onError(Status.PERMISSION_DENIED.asRuntimeException());
                return;
            }
            var reply = OnlineReply.newBuilder();
            boolean active;
            try {
                active = devices.online(input.getArea(), input.getAccessToken());
                if (active && input.hasRecipientDigest()) {
                    reply.setRecipientMatches(devices.matchesRecipient(input.getAccessToken(),input.getRecipientDigest()));
                }
            } catch (RuntimeException unavailable) {
                recordCheck(id, start, "unavailable");
                output.onError(Status.UNAVAILABLE.asRuntimeException());
                return;
            }
            recordCheck(id, start, active ? "active" : "denied");
            output.onNext(reply.setActive(active).build());
            output.onCompleted();
        }

        private static void recordCheck(UUID id, long start, String result) {
            LOG.info("merchant-online-check request={} result={} elapsedUs={}",
                    id, result, TimeUnit.NANOSECONDS.toMicros(System.nanoTime() - start));
        }
    }
}
