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

    private record Outcome(String state, String failure) {}

    String run(UUID id, UUID trace, boolean abandon) {
        while (true) {
            // The row lock serializes decisions only. Commit the intent before leaving for the network.
            Step step = transaction.execute(status -> decide(id, abandon));
            if (step.line == null) {
                return step.phase;
            }
            var line = step.line;
            Outcome outcome = call(trace, step);
            // A late reply cannot overwrite an outcome already recorded by another worker.
            int changed = trades.move(line.reservationId(), step.intent, outcome.state, outcome.failure);
            LOG.info("trade-step trace={} purchase={} reservation={} outcome={} applied={}",
                    trace, id, line.reservationId(), outcome, changed);
            if (changed == 1 && (outcome.state.equals("UNKNOWN") || outcome.state.equals(step.intent))) {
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
        trades.move(line.reservationId(), line.state(), intent, null);
        return new Step(phase, intent, line);
    }

    private Step transition(UUID id, String phase) {
        trades.transition(id, phase);
        if ("AWAITING_PAYMENT".equals(phase)) {
            UUID event = Ids.v7();
            trades.enqueue(id, event);
            trades.schedule(event);
        }
        return Step.done(phase);
    }

    private Outcome call(UUID trace, Step step) {
        var line = step.line;
        String uncertain = step.intent.equals("RESERVING") ? "UNKNOWN" : step.intent;
        try {
            Result result = switch (step.intent) {
                case "RESERVING" -> inventory.reserve(trace, line);
                case "RELEASING" -> inventory.release(trace, line.reservationId());
                case "CANCELLING" -> inventory.cancel(trace, line);
                default -> throw new IllegalStateException("Invalid inventory operation");
            };
            String state = switch (result) {
                case RESERVED -> step.intent.equals("RESERVING") ? "RESERVED" : "CONFLICT";
                case REJECTED, RELEASED, CANCELLED -> result.name();
                case NOT_FOUND, RESULT_UNSPECIFIED, UNRECOGNIZED -> uncertain;
                case CONFIRMED, STATUS_CONFLICT, PARAMETER_CONFLICT -> "CONFLICT";
            };
            return new Outcome(state, state.equals("CONFLICT") || state.equals(uncertain) ? result.name() : null);
        } catch (StatusRuntimeException failure) {
            var code = failure.getStatus().getCode();
            String kind = switch (code) {
                case INVALID_ARGUMENT, FAILED_PRECONDITION, OUT_OF_RANGE, PERMISSION_DENIED,
                        UNAUTHENTICATED, UNIMPLEMENTED -> "PERMANENT";
                case UNAVAILABLE, RESOURCE_EXHAUSTED -> "TRANSIENT";
                default -> "VERIFY";
            };
            LOG.warn("trade-failure trace={} reservation={} category={} status={}", trace, line.reservationId(), kind, code);
            return new Outcome(kind.equals("PERMANENT") ? "CONFLICT" : uncertain, kind + "/" + code);
        }
    }
}
