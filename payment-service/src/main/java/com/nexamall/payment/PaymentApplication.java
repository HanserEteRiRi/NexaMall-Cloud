package com.nexamall.payment;

import java.util.Map;

import io.grpc.Server;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

@SpringBootApplication
public class PaymentApplication {
    public static void main(String[] args) throws InterruptedException {
        var application = new SpringApplication(PaymentApplication.class);
        application.addInitializers(context -> configureRole(context.getEnvironment()));
        try (var context = application.run(args)) {
            Server server = context.getBeanProvider(Server.class).getIfAvailable();
            PaymentWorker worker = context.getBeanProvider(PaymentWorker.class).getIfAvailable();
            if (server != null) {
                server.awaitTermination();
            }
            if (worker != null) {
                worker.awaitTermination();
            }
        }
    }

    static void configureRole(ConfigurableEnvironment env) {
        boolean api = env.containsProperty("payment.mode");
        boolean command = env.containsProperty("payment.action");
        boolean worker = env.containsProperty("payment.role");
        if (!api && !command && !worker) return; // Migration only.
        if (!env.matchesProfiles("local") || (api && command) || (worker && (api || command))) {
            throw new IllegalArgumentException("Select only one of payment.mode, payment.action, payment.role under local");
        }
        if (worker && !"worker".equals(env.getProperty("payment.role"))
                || command && !"publish".equals(env.getProperty("payment.action"))
                || api && !java.util.Set.of("local", "container").contains(env.getProperty("payment.mode"))) {
            throw new IllegalArgumentException("Invalid payment role, action or mode");
        }
        if (env.getProperty("payment.shutdown-seconds", int.class, 5) < 1) {
            throw new IllegalArgumentException("Expected positive payment.shutdown-seconds");
        }
        if (worker) {
            env.getPropertySources().addLast(new MapPropertySource("paymentWorkerDefaults",
                    Map.of("spring.datasource.hikari.maximum-pool-size", env.getProperty("payment.worker.pool-size", "4"))));
        }
    }
}
