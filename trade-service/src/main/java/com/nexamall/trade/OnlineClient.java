package com.nexamall.trade;

import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import com.nexamall.access.ServiceTls;
import com.nexamall.identity.v1.BuyerOnlineGrpc;
import com.nexamall.identity.v1.OnlineRequest;
import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.netty.shaded.io.netty.handler.ssl.SslContextBuilder;
import io.grpc.netty.shaded.io.netty.handler.ssl.SslProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class OnlineClient implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(OnlineClient.class);
    private final ManagedChannel channel;
    private final AtomicLong calls = new AtomicLong();

    OnlineClient(Path directory, int port) throws Exception {
        var tls = GrpcSslContexts.configure(SslContextBuilder.forClient(), SslProvider.JDK)
                .keyManager(ServiceTls.keys(directory, "trade"))
                .trustManager(ServiceTls.trust(directory, "identity")).build();
        var network = com.nexamall.access.PcNetwork.current();
        var builder = NettyChannelBuilder.forAddress(network.host("identity"), port);
        if (network == com.nexamall.access.PcNetwork.LOCAL) builder.overrideAuthority("identity.test");
        channel = builder.sslContext(tls).disableRetry().build();
    }

    boolean check(String raw, UUID request) {
        var input = OnlineRequest.newBuilder().setAccessToken(raw).setRequestId(request.toString()).build();
        long start = System.nanoTime();
        long count = calls.incrementAndGet();
        String result = "unavailable";
        try {
            var reply = BuyerOnlineGrpc.newBlockingStub(channel)
                    .withDeadlineAfter(1500, TimeUnit.MILLISECONDS).check(input);
            if (!reply.hasActive()) throw Status.UNAVAILABLE.asRuntimeException();
            result = reply.getActive() ? "active" : "denied";
            return reply.getActive();
        } finally {
            LOG.info("online-rpc request={} count={} result={} elapsedUs={}",
                    request, count, result, TimeUnit.NANOSECONDS.toMicros(System.nanoTime() - start));
        }
    }

    @Override
    public void close() {
        channel.shutdownNow();
    }
}
