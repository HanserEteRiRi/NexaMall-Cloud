package com.nexamall.channel;

import java.io.IOException;
import java.net.InetSocketAddress;

import io.grpc.Server;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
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
        }
    }

    @Bean(destroyMethod = "shutdownNow")
    @Profile("local")
    @ConditionalOnProperty(name = "channel.mode")
    @DependsOnDatabaseInitialization
    Server channelServer(ChannelEndpoint endpoint, @Value("${channel.mode}") String mode,
                         @Value("${channel.port:9092}") int port) throws IOException {
        String address = switch (mode) {
            case "local" -> "127.0.0.1";
            case "container" -> "0.0.0.0";
            default -> throw new IllegalArgumentException("Expected local or container channel mode");
        };
        var server = NettyServerBuilder.forAddress(new InetSocketAddress(address, port))
                .addService(endpoint).build().start();
        LOG.info("channel-listener port={} address={} pid={}", server.getPort(), address, ProcessHandle.current().pid());
        return server;
    }
}
