package com.nexamall.payment;

import io.grpc.Server;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class PaymentApplication {
    public static void main(String[] args) throws InterruptedException {
        try (var context = SpringApplication.run(PaymentApplication.class, args)) {
            Server server = context.getBeanProvider(Server.class).getIfAvailable();
            if (server != null) {
                server.awaitTermination();
            }
        }
    }
}
