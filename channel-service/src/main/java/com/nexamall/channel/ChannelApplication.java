package com.nexamall.channel;

import java.io.IOException;
import java.net.InetSocketAddress;

import com.nexamall.telemetry.Calls;
import com.nexamall.telemetry.RpcTracing;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Server;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Profile;

@SpringBootApplication
public class ChannelApplication {
    private static final Logger LOG = LoggerFactory.getLogger(ChannelApplication.class);

    public static void main(String[] args) throws InterruptedException {
        var context = SpringApplication.run(ChannelApplication.class, args);
        Server server = context.getBeanProvider(Server.class).getIfAvailable();
        if (server != null) {
            server.awaitTermination();
        } else {
            context.close();
        }
    }

    @Bean(destroyMethod = "shutdownNow")
    @Profile("local")
    ManagedChannel paymentChannel(@Value("${channel.mode:local}") String mode,
                                  @Value("${channel.payment.host:}") String host,
                                  @Value("${channel.payment.port:9091}") int port) {
        String address = host.isBlank() ? ("container".equals(mode) ? "payment" : "127.0.0.1") : host;
        if (!address.equals("payment") && !address.equals("127.0.0.1")) {
            throw new IllegalArgumentException("Expected local payment service");
        }
        return ManagedChannelBuilder.forAddress(address, port).usePlaintext().intercept(RpcTracing.INSTANCE).build();
    }

    @Bean
    @Profile("local")
    @ConditionalOnProperty(name = "channel.action")
    ApplicationRunner channelCommand(ChannelEndpoint endpoint, @Value("${channel.action}") String action,
                                     @Value("${channel.attempt}") String attempt) {
        return args -> LOG.info("channel-result status={}", endpoint.runCommand(action, attempt));
    }

    @Bean(destroyMethod = "shutdownNow")
    @Profile("local")
    @ConditionalOnProperty(name = "channel.mode")
    @DependsOnDatabaseInitialization
    Server channelServer(ChannelEndpoint endpoint, @Value("${channel.mode}") String mode,
                         @Value("${channel.port:9092}") int port,
                         @Value("${nm.metrics.enabled:false}") boolean metrics) throws IOException {
        String address = switch (mode) {
            case "local" -> "127.0.0.1";
            case "container" -> "0.0.0.0";
            default -> throw new IllegalArgumentException("Expected local or container channel mode");
        };
        var builder = NettyServerBuilder.forAddress(new InetSocketAddress(address, port)).addService(endpoint);
        builder.intercept(RpcTracing.INSTANCE);
        if (metrics) builder.addStreamTracerFactory(Calls.grpc());
        var server = builder.build().start();
        LOG.info("channel-listener port={} address={} pid={}", server.getPort(), address, ProcessHandle.current().pid());
        return server;
    }
}
