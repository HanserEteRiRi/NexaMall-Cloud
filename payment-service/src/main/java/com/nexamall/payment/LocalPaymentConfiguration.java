package com.nexamall.payment;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.concurrent.TimeUnit;

import com.nexamall.payment.v1.ChannelGrpc;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

@Configuration(proxyBeanMethods = false)
@Profile("local")
@ConditionalOnProperty(name = "payment.mode")
class LocalPaymentConfiguration {
    private static final Logger LOG = LoggerFactory.getLogger(LocalPaymentConfiguration.class);
    private final boolean container;

    LocalPaymentConfiguration(@Value("${payment.mode}") String mode) {
        container = switch (mode) {
            case "local" -> false;
            case "container" -> true;
            default -> throw new IllegalArgumentException("Expected local or container payment mode");
        };
    }

    @Bean(destroyMethod = "shutdownNow")
    ManagedChannel simulator(@Value("${payment.channel.port:9092}") int port) {
        return ManagedChannelBuilder.forAddress(container ? "channel" : "127.0.0.1", port)
                .usePlaintext().build();
    }

    @Bean
    PaymentChannel paymentChannel(ManagedChannel simulator) {
        var stub = ChannelGrpc.newBlockingStub(simulator);
        return request -> {
            var result = stub.withDeadlineAfter(3, TimeUnit.SECONDS).query(request);
            if (!result.hasOperation() || !request.equals(result.getOperation())) {
                throw Status.DATA_LOSS.withDescription("Channel operation mismatch").asRuntimeException();
            }
            return result;
        };
    }

    @Bean(destroyMethod = "shutdownNow")
    @DependsOnDatabaseInitialization
    Server paymentServer(PaymentChannel channel, @Value("${payment.port:9091}") int port) throws IOException {
        var address = new InetSocketAddress(container ? "0.0.0.0" : "127.0.0.1", port);
        var server = NettyServerBuilder.forAddress(address).addService(new PaymentsEndpoint(channel)).build().start();
        LOG.info("payment-listener port={}", server.getPort());
        return server;
    }
}
