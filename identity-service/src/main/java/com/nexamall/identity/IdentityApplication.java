package com.nexamall.identity;

import java.io.IOException;

import org.flywaydb.core.Flyway;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class IdentityApplication {
    public static void main(String[] args) throws IOException {
        var network = com.nexamall.access.PcNetwork.check("identity", System.getenv(), args);
        if (network == com.nexamall.access.PcNetwork.ISOLATED) {
            args = new String[]{"--server.address=" + network.bind(), "--server.shutdown=graceful"};
        }
        String mode = System.getenv().getOrDefault("IDENTITY_MODE", "serve");
        if ("prepare".equals(mode)) {
            try {
                IdentityPrepare.run(System.getenv());
            } catch (RuntimeException failure) {
                // Database exceptions can contain row data. Keep the one-shot process output private.
                throw new IllegalStateException("Identity preparation failed: " + failure.getClass().getSimpleName());
            }
            return;
        }
        if ("migrate".equals(mode)) {
            String user = System.getenv("SPRING_DATASOURCE_USERNAME");
            if (!"identity_migrate".equals(user)) throw new IllegalStateException("Migration role required");
            Flyway.configure().dataSource(System.getenv("SPRING_DATASOURCE_URL"), user,
                    System.getenv("SPRING_DATASOURCE_PASSWORD")).cleanDisabled(true).load().migrate();
            return;
        }
        if (!"serve".equals(mode)) throw new IllegalArgumentException("Invalid identity mode");
        var app = SpringApplication.run(IdentityApplication.class, args);
        if (Boolean.parseBoolean(System.getenv("IDENTITY_EXIT_ON_EOF"))) {
            try (app) {
                System.in.transferTo(java.io.OutputStream.nullOutputStream());
            }
        }
    }
}
