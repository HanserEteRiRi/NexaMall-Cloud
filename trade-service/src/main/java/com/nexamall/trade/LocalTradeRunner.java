package com.nexamall.trade;

import java.util.UUID;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

@Component
@Profile("local")
record LocalTradeRunner(Environment env, InventoryClient inventory, LocalCheckout checkout,
                        TradeMapper trades, TradeSaga saga, LocalWorker worker, LocalKafka kafka,
                        LocalCheckpoint checkpoint, PaymentCommands payments, PaymentResults results) implements ApplicationRunner {
    private static final Logger LOG = LoggerFactory.getLogger(LocalTradeRunner.class);

    @Override
    public void run(ApplicationArguments args) {
        if (env.containsProperty("trade.role")) return;
        String action = env.getRequiredProperty("trade.action");
        if ("consume-results".equals(action)) {
            results.consume(env.getProperty("trade.count", Integer.class, 1));
            return;
        }
        if ("publish".equals(action) || "consume".equals(action)) {
            int count = env.getProperty("trade.count", Integer.class, 1);
            if (count <= 0) {
                throw new IllegalArgumentException("Expected positive count");
            }
            if ("publish".equals(action)) {
                kafka.publish(count);
            } else {
                kafka.consume(count);
            }
            return;
        }
        if ("due".equals(action)) {
            worker.due();
            return;
        }
        if ("find".equals(action)) {
            var trace = UUID.randomUUID();
            var id = UUID.fromString(env.getRequiredProperty("trade.reservation"));
            LOG.info("trade-result trace={} result={}", trace, inventory.find(trace, id).getResult());
            return;
        }
        long buyer = env.getRequiredProperty("trade.buyer", Long.class);
        String key = env.getRequiredProperty("trade.key");
        var purchase = switch (action) {
            case "prepare", "submit" -> checkout.prepare(buyer, key, env.getRequiredProperty("trade.items"));
            case "recover", "abandon", "pay", "query-pay", "close-attempt", "advance", "check-due",
                    "refund", "query-refund" -> trades.find(buyer, key);
            default -> throw new IllegalArgumentException("Unknown local trade command");
        };
        if (purchase == null) {
            LOG.info("trade-result result=NOT_FOUND");
            return;
        }
        if ("advance".equals(action)) {
            results.advance(purchase.id());
            return;
        }
        if ("check-due".equals(action)) {
            payments.checkDue(purchase);
            return;
        }
        if (action.equals("pay") || action.equals("query-pay") || action.equals("close-attempt")
                || action.equals("refund") || action.equals("query-refund")) {
            payments.execute(action, purchase);
            return;
        }
        var trace = UUID.randomUUID();
        LOG.info("trade-start trace={} purchase={} action={}", trace, purchase.id(), action);
        String result = "prepare".equals(action) || "PARAMETER_CONFLICT".equals(purchase.phase())
                ? purchase.phase() : saga.run(purchase.id(), trace, "abandon".equals(action));
        if ("submit".equals(action) && "AWAITING_PAYMENT".equals(result)) {
            checkpoint.reach("submitted");
        }
        if ("FAILED".equals(result)) {
            LOG.info("trade-result trace={} purchase={} result=CONFLICT phase=FAILED", trace, purchase.id());
        } else {
            LOG.info("trade-result trace={} purchase={} result={}", trace, purchase.id(), result);
        }
        if (result.equals("SHORTAGE")) {
            var items = trades.lines(purchase.id()).stream().collect(Collectors.partitioningBy(
                    line -> line.state().equals("REJECTED"),
                    Collectors.mapping(line -> line.shopId() + ":" + line.skuId() + ":" + line.quantity(),
                            Collectors.joining(","))));
            LOG.info("trade-shortage purchase={} shortage={} remaining={}", purchase.id(), items.get(true), items.get(false));
        }
    }
}
