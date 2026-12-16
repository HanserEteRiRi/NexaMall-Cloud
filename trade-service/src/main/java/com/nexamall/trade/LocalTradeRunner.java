package com.nexamall.trade;

import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

@Component
@Profile("local")
record LocalTradeRunner(Environment env, InventoryClient inventory) implements ApplicationRunner {
    private static final Logger LOG = LoggerFactory.getLogger(LocalTradeRunner.class);

    @Override
    public void run(ApplicationArguments args) {
        String action = env.getRequiredProperty("trade.action");
        if (!"find".equals(action)) {
            throw new IllegalArgumentException("Unknown local trade command");
        }
        var trace = UUID.randomUUID();
        var id = UUID.fromString(env.getRequiredProperty("trade.reservation"));
        LOG.info("trade-result trace={} result={}", trace, inventory.find(trace, id).getResult());
    }
}
