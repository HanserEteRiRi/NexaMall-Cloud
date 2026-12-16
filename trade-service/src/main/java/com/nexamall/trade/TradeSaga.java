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

    private record Step(String phase, String intent, TradeMapper.Line line) {
        static Step done(String phase) {
            return new Step(phase, null, null);
        }
    }

    String run(UUID id, boolean abandon) {
        while (true) {
            // The row lock serializes decisions only. Commit the intent before leaving for the network.
            Step step = transaction.execute(status -> decide(id, abandon));
            if (step.line == null) {
                return step.phase;
            }
            var line = step.line;
            String outcome = call(id, step);
            // A late reply cannot overwrite an outcome already recorded by another worker.
            int changed = trades.move(line.reservationId(), step.intent, outcome);
            LOG.info("trade-step trace={} reservation={} outcome={} applied={}", id, line.reservationId(), outcome, changed);
            if (changed == 1 && (outcome.equals("UNKNOWN") || outcome.equals(step.intent))) {
                return step.phase;
            }
        }
    }

    private Step decide(UUID id, boolean abandon) {
        String phase = trades.lock(id);
        if (phase.equals("COMPENSATING") || phase.equals("CANCELLING")) {
            return compensate(id, phase);
        }
        if (!phase.equals("PREPARING")) {
            return Step.done(phase);
        }
        var lines = trades.lines(id);
        if (lines.stream().anyMatch(line -> line.state().equals("REJECTED"))) {
            trades.transition(id, "COMPENSATING");
            return compensate(id, "COMPENSATING");
        }
        if (abandon || lines.stream().anyMatch(line -> line.state().equals("RELEASED") || line.state().equals("CANCELLED"))) {
            trades.transition(id, "CANCELLING");
            return compensate(id, "CANCELLING");
        }
        for (var line : lines) {
            switch (line.state()) {
                case "RESERVED" -> { continue; }
                case "NEW", "UNKNOWN", "RESERVING" -> {
                    return intent(phase, line, "RESERVING");
                }
                default -> { return Step.done("CONFLICT"); }
            }
        }
        return transition(id, "AWAITING_PAYMENT");
    }

    private Step compensate(UUID id, String phase) {
        for (var line : trades.lines(id)) {
            switch (line.state()) {
                case "NEW", "REJECTED", "RELEASED", "CANCELLED" -> { continue; }
                case "RESERVED", "RELEASING" -> { return intent(phase, line, "RELEASING"); }
                case "UNKNOWN", "RESERVING", "CANCELLING" -> { return intent(phase, line, "CANCELLING"); }
                default -> { return Step.done("CONFLICT"); }
            }
        }
        return transition(id, phase.equals("COMPENSATING") ? "SHORTAGE" : "ABANDONED");
    }

    private Step intent(String phase, TradeMapper.Line line, String intent) {
        trades.move(line.reservationId(), line.state(), intent);
        return new Step(phase, intent, line);
    }

    private Step transition(UUID id, String phase) {
        trades.transition(id, phase);
        return Step.done(phase);
    }

    private String call(UUID id, Step step) {
        var line = step.line;
        String uncertain = step.intent.equals("RESERVING") ? "UNKNOWN" : step.intent;
        try {
            Result result = switch (step.intent) {
                case "RESERVING" -> inventory.reserve(id, line);
                case "RELEASING" -> inventory.release(id, line.reservationId());
                case "CANCELLING" -> inventory.cancel(id, line);
                default -> throw new IllegalStateException("Invalid inventory operation");
            };
            return switch (result) {
                case RESERVED -> step.intent.equals("RESERVING") ? "RESERVED" : "CONFLICT";
                case REJECTED, RELEASED, CANCELLED -> result.name();
                case NOT_FOUND, RESULT_UNSPECIFIED, UNRECOGNIZED -> uncertain;
                case CONFIRMED, STATUS_CONFLICT, PARAMETER_CONFLICT -> "CONFLICT";
            };
        } catch (StatusRuntimeException failure) {
            LOG.warn("trade-unknown trace={} reservation={} status={}", id, line.reservationId(), failure.getStatus().getCode());
            return uncertain;
        }
    }
}
