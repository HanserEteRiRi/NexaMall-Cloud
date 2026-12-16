package com.nexamall.trade;

import java.util.UUID;

import com.nexamall.inventory.v1.Result;
import io.grpc.StatusRuntimeException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
record TradeSaga(TradeMapper trades, InventoryClient inventory, TransactionTemplate transaction) {
    private static final Logger LOG = LoggerFactory.getLogger(TradeSaga.class);

    private record Step(String phase, TradeMapper.Line line) {}

    String run(UUID id) {
        while (true) {
            // The row lock serializes decisions only. Commit the intent before leaving for the network.
            Step step = transaction.execute(status -> decide(id));
            if (step.line == null) {
                return step.phase;
            }
            var line = step.line;
            String outcome = reserve(id, line);
            // A late reply cannot overwrite an outcome already recorded by another worker.
            int changed = trades.move(line.reservationId(), "RESERVING", outcome);
            LOG.info("trade-step trace={} reservation={} outcome={} applied={}", id, line.reservationId(), outcome, changed);
            if (outcome.equals("UNKNOWN")) {
                return "PREPARING";
            }
        }
    }

    private Step decide(UUID id) {
        String phase = trades.lock(id);
        if (!phase.equals("PREPARING")) {
            return new Step(phase, null);
        }
        for (var line : trades.lines(id)) {
            switch (line.state()) {
                case "RESERVED" -> { continue; }
                case "NEW", "UNKNOWN", "RESERVING" -> {
                    trades.move(line.reservationId(), line.state(), "RESERVING");
                    return new Step(phase, line);
                }
                case "REJECTED" -> { return transition(id, "COMPENSATING"); }
                case "RELEASED", "CANCELLED" -> { return transition(id, "CANCELLING"); }
                default -> { return new Step("CONFLICT", null); }
            }
        }
        return transition(id, "AWAITING_PAYMENT");
    }

    private Step transition(UUID id, String phase) {
        trades.transition(id, phase);
        return new Step(phase, null);
    }

    private String reserve(UUID id, TradeMapper.Line line) {
        try {
            Result result = inventory.reserve(id, line);
            return switch (result) {
                case RESERVED, REJECTED, RELEASED, CANCELLED -> result.name();
                case NOT_FOUND, RESULT_UNSPECIFIED, UNRECOGNIZED -> "UNKNOWN";
                case CONFIRMED, STATUS_CONFLICT, PARAMETER_CONFLICT -> "CONFLICT";
            };
        } catch (StatusRuntimeException failure) {
            LOG.warn("trade-unknown trace={} reservation={} status={}", id, line.reservationId(), failure.getStatus().getCode());
            return "UNKNOWN";
        }
    }
}
