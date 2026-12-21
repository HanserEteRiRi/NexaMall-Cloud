package com.nexamall.trade;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import com.nexamall.inventory.v1.Result;
import io.grpc.StatusRuntimeException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
record TradeSaga(TradeMapper trades, InventoryClient inventory, TransactionTemplate transaction,
                 @Value("${trade.expiry-seconds:900}") int expirySeconds) {
    private static final Logger LOG = LoggerFactory.getLogger(TradeSaga.class);

    TradeSaga {
        if (expirySeconds <= 0) throw new IllegalArgumentException("Expected positive purchase lifetime");
    }

    private record Step(String phase, String intent, TradeMapper.Line line) {
        static Step done(String phase) {
            return new Step(phase, null, null);
        }
    }

    private record Outcome(String state, String failure) {}

    String run(UUID id, UUID trace, boolean abandon) {
        return run(id, trace, abandon, () -> { });
    }

    String run(UUID id, UUID trace, boolean abandon, Runnable guard) {
        var deferred = new HashSet<UUID>();
        while (true) {
            // The row lock serializes decisions only. Commit the intent before leaving for the network.
            Step step = transaction.execute(status -> {
                guard.run();
                return decide(id, abandon, deferred);
            });
            if (step.line == null) {
                return step.phase;
            }
            var line = step.line;
            Outcome outcome = call(trace, step);
            // A late reply cannot overwrite an outcome already recorded by another worker.
            int changed = transaction.execute(status -> {
                guard.run();
                if (outcome.failure == null) {
                    return trades.move(line.reservationId(), step.intent, outcome.state);
                }
                if (step.intent.equals("RESERVING")) {
                    return trades.failReserve(line.reservationId(), outcome.state, outcome.failure, trace);
                }
                // Defer this line but let other compensations run.
                deferred.add(line.reservationId());
                return trades.failCompensation(line.reservationId(), step.intent, outcome.failure, trace,
                        outcome.state.equals("REVIEW"));
            });
            LOG.info("trade-step trace={} purchase={} reservation={} outcome={} applied={}",
                    trace, id, line.reservationId(), outcome, changed);
            if (changed == 1 && outcome.state.equals("UNKNOWN")) {
                return step.phase;
            }
        }
    }

    private Step decide(UUID id, boolean abandon, Set<UUID> deferred) {
        String phase = trades.lock(id);
        switch (phase) {
            case "PREPARING", "COMPENSATING", "CANCELLING", "FAILING" -> { }
            default -> { return Step.done(phase); }
        }

        var lines = trades.lines(id);
        String direction = phase;
        if (lines.stream().anyMatch(line -> line.state().equals("CONFLICT") || line.state().equals("REVIEW"))) {
            direction = "FAILING";
        } else if (phase.equals("PREPARING")) {
            if (lines.stream().anyMatch(line -> line.state().equals("REJECTED"))) {
                direction = "COMPENSATING";
            } else if (abandon || lines.stream().anyMatch(line ->
                    line.state().equals("RELEASED") || line.state().equals("CANCELLED"))) {
                direction = "CANCELLING";
            }
        }
        if (!direction.equals(phase)) {
            trades.transition(id, direction, expirySeconds);
        }
        if (!direction.equals("PREPARING")) {
            return compensate(id, direction, lines, deferred);
        }
        for (var line : lines) {
            switch (line.state()) {
                case "RESERVED" -> { continue; }
                case "NEW", "UNKNOWN", "RESERVING" -> { return intent(phase, line, "RESERVING"); }
                default -> throw new IllegalStateException("Unexpected forward state " + line.state());
            }
        }
        return transition(id, "AWAITING_PAYMENT");
    }

    private Step compensate(UUID id, String phase, List<TradeMapper.Line> lines, Set<UUID> deferred) {
        boolean pending = false;
        boolean review = false;
        for (var line : lines) {
            switch (line.state()) {
                case "NEW", "REJECTED", "RELEASED", "CANCELLED" -> { continue; }
                case "REVIEW" -> {
                    review = true;
                    continue;
                }
                default -> { }
            }
            if (deferred.contains(line.reservationId())) {
                pending = true;
                continue;
            }
            return switch (line.state()) {
                case "RESERVED", "RELEASING" -> intent(phase, line, "RELEASING");
                // Even a definite RPC error cannot rule out an earlier or concurrent attempt.
                case "CONFLICT", "UNKNOWN", "RESERVING", "CANCELLING" -> intent(phase, line, "CANCELLING");
                default -> throw new IllegalStateException("Unexpected compensation state " + line.state());
            };
        }
        if (pending) {
            return Step.done(phase);
        }
        if (review) {
            return transition(id, "REVIEW");
        }
        return transition(id, switch (phase) {
            case "FAILING" -> "FAILED";
            case "COMPENSATING" -> "SHORTAGE";
            case "CANCELLING" -> "ABANDONED";
            default -> throw new IllegalStateException("Unexpected phase " + phase);
        });
    }

    private Step intent(String phase, TradeMapper.Line line, String intent) {
        trades.move(line.reservationId(), line.state(), intent);
        return new Step(phase, intent, line);
    }

    private Step transition(UUID id, String phase) {
        trades.transition(id, phase, expirySeconds);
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
                case "RELEASING" -> inventory.release(trace, line);
                case "CANCELLING" -> inventory.cancel(trace, line);
                default -> throw new IllegalStateException("Invalid inventory operation");
            };
            String state = switch (result) {
                case RESERVED -> step.intent.equals("RESERVING") ? "RESERVED" : "REVIEW";
                case REJECTED, RELEASED, CANCELLED -> result.name();
                case NOT_FOUND, RESULT_UNSPECIFIED, UNRECOGNIZED -> uncertain;
                case CONFIRMED, STATUS_CONFLICT, PARAMETER_CONFLICT -> "REVIEW";
            };
            return new Outcome(state, state.equals("REVIEW") || state.equals(uncertain) ? result.name() : null);
        } catch (StatusRuntimeException failure) {
            var code = failure.getStatus().getCode();
            String kind = switch (code) {
                case INVALID_ARGUMENT, FAILED_PRECONDITION, OUT_OF_RANGE, PERMISSION_DENIED,
                        UNAUTHENTICATED, UNIMPLEMENTED -> "PERMANENT";
                case UNAVAILABLE, RESOURCE_EXHAUSTED -> "TRANSIENT";
                default -> "VERIFY";
            };
            LOG.warn("trade-failure trace={} reservation={} category={} status={}", trace, line.reservationId(), kind, code);
            String permanent = step.intent.equals("RESERVING") ? "CONFLICT" : "REVIEW";
            return new Outcome(kind.equals("PERMANENT") ? permanent : uncertain, kind + "/" + code);
        }
    }
}
