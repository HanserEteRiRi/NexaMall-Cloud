package com.nexamall.trade;

import java.util.UUID;

import com.nexamall.telemetry.Signals;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
@Profile("local")
final class Recovery {
    private static final Logger LOG = LoggerFactory.getLogger(Recovery.class);
    private final JdbcTemplate db;
    private final PaymentResults results;
    private final TradeSaga saga;
    private final LocalCheckpoint checkpoint;
    private final String owner;
    private final int seconds;

    Recovery(JdbcTemplate db, PaymentResults results, TradeSaga saga, LocalCheckpoint checkpoint,
             @Value("${HOSTNAME:worker}") String host,
             @Value("${trade.worker.lease-seconds:60}") int seconds) {
        if (seconds < 2 || seconds > 600) throw new IllegalArgumentException("Invalid recovery lease");
        this.db = db;
        this.results = results;
        this.saga = saga;
        this.checkpoint = checkpoint;
        this.owner = host + "-" + UUID.randomUUID();
        this.seconds = seconds;
    }

    private record Lease(UUID id, long generation) {}

    private record Claim(Lease lease, String phase, long claimedMs, boolean expired) {}

    // Carry the original claimant's generation through advance(), even if ownership changes mid-RPC.
    record LeaseGuard(long generation, Runnable check) implements Runnable {
        @Override
        public void run() {
            check.run();
        }
    }

    private static final String OWNED = """
             WHERE id=? AND recovery_generation=? AND recovery_owner=? AND recovery_until>clock_timestamp()
            """;

    // The caller holds this lock only within its local business transaction.
    private void guard(Lease lease) {
        if (db.queryForList("SELECT id FROM trade.purchase " + OWNED + " FOR UPDATE",
                UUID.class, lease.id, lease.generation, owner).isEmpty()) {
            throw new IllegalStateException("Lost recovery lease");
        }
    }

    void poll() {
        var claim = db.query("""
                WITH candidate AS (
                    SELECT p.id,p.recovery_until IS NOT NULL AS expired FROM trade.purchase p
                     WHERE recovery_after<=now() AND (recovery_until IS NULL OR recovery_until<=now())
                       AND (phase IN ('PREPARING','COMPENSATING','CANCELLING','FAILING','CLOSING')
                            OR (phase='PAID' AND (
                         EXISTS (SELECT FROM trade.line WHERE purchase_id=p.id AND state='CONFIRMING')
                         OR EXISTS (SELECT FROM trade.shop_order WHERE purchase_id=p.id AND fulfillment='BLOCKED')
                         OR EXISTS (SELECT FROM trade.refund r JOIN trade.refund_line d USING(refund_id)
                                     WHERE r.purchase_id=p.id AND r.status='REFUNDED' AND d.state='PENDING'))))
                     ORDER BY recovery_after,id LIMIT 1 FOR UPDATE SKIP LOCKED
                )
                UPDATE trade.purchase p SET recovery_generation=recovery_generation+1,
                       recovery_owner=?,recovery_until=clock_timestamp()+?*interval '1 second'
                  FROM candidate c WHERE p.id=c.id RETURNING p.id,p.recovery_generation,p.phase,
                    floor(extract(epoch FROM p.recovery_until)*1000)::bigint,c.expired
                """, (rs, n) -> new Claim(new Lease(rs.getObject(1, UUID.class), rs.getLong(2)),
                        rs.getString(3), rs.getLong(4) - seconds * 1000L, rs.getBoolean(5)), owner, seconds)
                .stream().findFirst().orElse(null);
        if (claim == null) return;
        var lease = claim.lease;
        LOG.info("recovery-claim owner={} lease={} claimed_ms={}", owner, lease, claim.claimedMs);
        try (var s = Signals.open("trade.recovery", lease.id.toString())) {
            s.generation(lease.generation);
            String event = claim.expired ? "recovery.takeover" : "recovery.claim";
            Signals.count(event);
            s.log(event);
            resume(claim, s);
        }
    }

    private void resume(Claim claim, Signals s) {
        var lease = claim.lease;
        boolean done = false;
        try {
            checkpoint.reach("recovery-claimed");
            if (claim.phase.equals("PAID") || claim.phase.equals("CLOSING")) {
                results.advance(lease.id, new LeaseGuard(lease.generation, () -> guard(lease)));
                done = true;
            } else {
                String phase = saga.run(lease.id, Ids.v7(), false, () -> guard(lease));
                done = switch (phase) {
                    case "PREPARING", "COMPENSATING", "CANCELLING", "FAILING" -> false;
                    default -> true;
                };
            }
        } finally {
            int applied = db.update("""
                    UPDATE trade.purchase SET recovery_owner=NULL,recovery_until=NULL,
                        recovery_failures=CASE WHEN ? THEN 0 ELSE recovery_failures+1 END,
                        recovery_after=clock_timestamp()+interval '1 second'*
                            CASE WHEN ? THEN 0 ELSE power(2,LEAST(6,recovery_failures)) END
                    """ + OWNED, done, done, lease.id, lease.generation, owner);
            LOG.info("recovery-finish owner={} lease={} done={} applied={}", owner, lease, done, applied);
            String event = applied == 0 ? "recovery.stale" : done ? "recovery.finished" : "recovery.backoff";
            if (applied == 0 || !done) s.failure(applied == 0 ? "LEASE_LOST" : "INCOMPLETE");
            Signals.count(event);
            s.log(event);
        }
    }
}
