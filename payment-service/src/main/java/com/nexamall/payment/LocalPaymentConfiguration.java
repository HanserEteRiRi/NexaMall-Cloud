package com.nexamall.payment;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.concurrent.TimeUnit;

import com.nexamall.telemetry.Calls;
import com.nexamall.telemetry.RpcTracing;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Server;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

@Configuration(proxyBeanMethods = false)
@Profile("local")
@ConditionalOnProperty(name = "payment.mode")
final class LocalPaymentConfiguration {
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
                .usePlaintext().intercept(RpcTracing.INSTANCE).build();
    }

    @Bean
    PaymentChannel paymentChannel(ManagedChannel simulator) {
        return new LocalChannel(simulator);
    }

    @Bean
    PaymentService paymentService(PaymentChannel channel, JdbcTemplate db, TransactionTemplate tx) {
        return new PaymentService(channel, db, tx);
    }

    @Bean
    DisposableBean paymentDrain(Server server, @Value("${payment.shutdown-seconds:5}") int seconds) {
        // Destroyed before its Server dependency and the underlying simulator channel.
        return () -> {
            server.shutdown();
            try {
                if (!server.awaitTermination(seconds, TimeUnit.SECONDS)) server.shutdownNow();
            } catch (InterruptedException interrupted) {
                server.shutdownNow();
                Thread.currentThread().interrupt();
            }
            LOG.info("payment-listener stopped");
        };
    }

    @Bean(destroyMethod = "shutdownNow")
    @DependsOnDatabaseInitialization
    Server paymentServer(PaymentService payments, @Value("${payment.port:9091}") int port,
                         @Value("${nm.metrics.enabled:false}") boolean metrics) throws IOException {
        var address = new InetSocketAddress(container ? "0.0.0.0" : "127.0.0.1", port);
        var builder = NettyServerBuilder.forAddress(address).addService(new PaymentsEndpoint(payments));
        builder.intercept(RpcTracing.INSTANCE);
        if (metrics) builder.addStreamTracerFactory(Calls.grpc());
        var server = builder.build().start();
        LOG.info("payment-listener port={}", server.getPort());
        return server;
    }
}
