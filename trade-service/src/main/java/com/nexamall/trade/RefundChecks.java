package com.nexamall.trade;

import java.util.UUID;

import com.nexamall.payment.v1.Status;
import com.nexamall.telemetry.Signals;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
@Profile("local")
record RefundChecks(JdbcTemplate db, PaymentCommands payments,
                    @Value("${trade.worker.review-seconds:300}") int reviewSeconds) {
    private static final Logger LOG = LoggerFactory.getLogger(RefundChecks.class);

    RefundChecks {
        if (reviewSeconds < 1) throw new IllegalArgumentException("Invalid refund review interval");
    }

    private record Check(UUID id, TradeMapper.Purchase purchase, long shop, String key, long generation) {}

    void poll() {
        // One autocommit claim. Its deadline covers both ten-second RPCs.
        var check = db.query("""
                WITH candidate AS (
                    SELECT refund_id FROM trade.refund
                    WHERE status='PENDING' AND check_after<=now()
                      AND (check_state='PENDING_CHECK' OR
                           (check_state='REVIEW' AND check_result IN ('PENDING','UNKNOWN','NOT_FOUND')))
                    ORDER BY check_after,refund_id LIMIT 1 FOR UPDATE SKIP LOCKED
                )
                UPDATE trade.refund r SET check_generation=check_generation+1,
                    check_after=clock_timestamp()+interval '30 seconds'
                FROM candidate c, trade.purchase p
                WHERE c.refund_id=r.refund_id AND p.id=r.purchase_id
                RETURNING r.refund_id,p.id,p.request,p.phase,r.shop_id,r.refund_key,r.check_generation
                """, (rs, row) -> new Check(rs.getObject(1, UUID.class),
                new TradeMapper.Purchase(rs.getObject(2, UUID.class), rs.getString(3), rs.getString(4)),
                rs.getLong(5), rs.getString(6), rs.getLong(7))).stream().findFirst().orElse(null);
        if (check == null) return;
        try (var s = Signals.open("trade.refund.check", check.purchase.id().toString())) {
            s.refund(check.id.toString());
            s.generation(check.generation);
            Signals.count("refund.check");
            s.log("refund.check");
            verify(check, s);
        }
    }

    private void verify(Check check, Signals s) {
        Status result = invoke(check, "query-refund");
        // A crash can precede either the payment ledger insert or the channel call.
        // The latter looks UNKNOWN to trade. Both layers deduplicate the original refund ID.
        if ((result == Status.NOT_FOUND || result == Status.UNKNOWN) && !Thread.currentThread().isInterrupted()) {
            Signals.count("refund.retry");
            s.log("refund.retry");
            result = invoke(check, "refund");
        }
        String state = switch (result) {
            case REFUNDED, FAILED -> "WAITING_RESULT";
            case CONFLICT, REVIEW -> "REVIEW";
            default -> check.generation() >= 3 ? "REVIEW" : "PENDING_CHECK";
        };
        int delay = state.equals("REVIEW") ? reviewSeconds : check.generation() == 1 ? 2 : 5;
        int applied = db.update("""
                UPDATE trade.refund SET check_state=?,check_result=?,
                    check_after=CASE WHEN ? THEN NULL ELSE clock_timestamp()+? * interval '1 second' END
                WHERE refund_id=? AND check_generation=? AND status='PENDING' AND check_after>clock_timestamp()
                """, state, result.name(), state.equals("WAITING_RESULT"), delay, check.id(), check.generation());
        LOG.info("refund-check refund={} generation={} outcome={} state={} applied={}",
                check.id(), check.generation(), result, state, applied);
        if (applied == 0) s.log("refund.check.stale");
        else s.log("refund.check." + result.name());
    }

    private Status invoke(Check check, String action) {
        var reply = payments.invoke(action, check.purchase(), "", check.shop(), check.key());
        return check.id().toString().equals(reply.getOperation().getRefundId()) ? reply.getStatus() : Status.CONFLICT;
    }
}
