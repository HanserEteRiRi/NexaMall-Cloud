package com.nexamall.merchant;

import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import com.nexamall.access.ServiceTls;
import com.nexamall.identity.v1.MerchantOnlineGrpc;
import com.nexamall.identity.v1.MerchantOnlineRequest;
import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.netty.shaded.io.netty.handler.ssl.SslContextBuilder;
import io.grpc.netty.shaded.io.netty.handler.ssl.SslProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class MerchantOnline implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(MerchantOnline.class);
    private final ManagedChannel channel;

    MerchantOnline(Path directory, int port) throws Exception {
        var tls = GrpcSslContexts.configure(SslContextBuilder.forClient(), SslProvider.JDK)
                .keyManager(ServiceTls.keys(directory, "merchant"))
                .trustManager(ServiceTls.trust(directory, "identity")).build();
        var network = com.nexamall.access.PcNetwork.current();
        var builder = NettyChannelBuilder.forAddress(network.host("identity"), port);
        if (network == com.nexamall.access.PcNetwork.LOCAL) builder.overrideAuthority("identity.test");
        channel = builder.sslContext(tls).disableRetry().build();
    }

    boolean check(String area, String raw, UUID request,String recipient) {
        if (!"merchant".equals(area) && !"platform".equals(area)) return false;
        var input = MerchantOnlineRequest.newBuilder().setArea(area)
                .setAccessToken(raw).setRequestId(request.toString());
        if (recipient!=null) input.setRecipientDigest(recipient);
        long start = System.nanoTime();
        String result = "unavailable";
        try {
            var reply = MerchantOnlineGrpc.newBlockingStub(channel)
                    .withDeadlineAfter(1500, TimeUnit.MILLISECONDS).check(input.build());
            if (!reply.hasActive()) throw Status.UNAVAILABLE.asRuntimeException();
            result = reply.getActive() ? "active" : "denied";
            if (recipient!=null && reply.getActive()) {
                if (!reply.hasRecipientMatches()) throw Status.UNAVAILABLE.asRuntimeException();
                if (!reply.getRecipientMatches()) throw new Rejected(404);
            }
            return reply.getActive();
        } finally {
            LOG.info("merchant-online-rpc request={} result={} elapsedUs={}",
                    request, result, TimeUnit.NANOSECONDS.toMicros(System.nanoTime() - start));
        }
    }

    @Override
    public void close() {
        channel.shutdownNow();
    }
}
