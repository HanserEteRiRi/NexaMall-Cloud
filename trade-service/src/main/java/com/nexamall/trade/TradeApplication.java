package com.nexamall.trade;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class TradeApplication {
    public static void main(String[] args) throws Exception {
        com.nexamall.access.PcNetwork.check("trade", System.getenv(), args);
        String roleName = System.getenv("TRADE_ROLE");
        if ("migrate".equals(roleName) || "prepare".equals(roleName)) {
            TradeSetup.run(System.getenv(), args);
            return;
        }
        if ("orders".equals(System.getenv("TRADE_ROLE"))) {
            if (args.length!=0 || System.getenv("SPRING_PROFILES_ACTIVE")!=null || System.getenv("TRADE_ACTION")!=null)
                throw new IllegalArgumentException("Standalone order reader does not accept local actions or profiles");
            OrderServer.run();
            return;
        }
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
