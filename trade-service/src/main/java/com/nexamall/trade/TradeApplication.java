package com.nexamall.trade;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class TradeApplication {
    public static void main(String[] args) {
        var application = new SpringApplication(TradeApplication.class);
        application.addInitializers(ctx -> {
            var env = ctx.getEnvironment();
            var role = env.getProperty("trade.role");
            if (role != null && (!env.matchesProfiles("local") || env.containsProperty("trade.action")
                    || !("api".equals(role) || "worker".equals(role)))) {
                throw new IllegalArgumentException("Choose only trade.action or trade.role=api|worker under local");
            }
        });
        var context = application.run(args);
        if (!context.getEnvironment().containsProperty("trade.role")) {
            context.close();
        }
    }
}
