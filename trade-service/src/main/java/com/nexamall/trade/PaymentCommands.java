package com.nexamall.trade;

import java.util.UUID;
import java.util.concurrent.TimeUnit;

import com.nexamall.payment.v1.AttemptKey;
import com.nexamall.payment.v1.ExpireRequest;
import com.nexamall.payment.v1.Item;
import com.nexamall.payment.v1.Outcome;
import com.nexamall.payment.v1.PaymentsGrpc;
import com.nexamall.payment.v1.Shop;
import com.nexamall.payment.v1.Snapshot;
import com.nexamall.payment.v1.StartRequest;
import com.nexamall.payment.v1.Status;
import com.nexamall.telemetry.RpcTracing;
import io.grpc.ManagedChannel;
import io.grpc.StatusRuntimeException;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Component
@Profile("local")
final class PaymentCommands {
    private static final Logger LOG = LoggerFactory.getLogger(PaymentCommands.class);
    private final JdbcClient db;
    private final Environment env;
    private final int reviewSeconds;

    private final RefundSaga refunds;

    PaymentCommands(JdbcClient db, Environment env, RefundSaga refunds) {
        this.refunds = refunds;
        this.db = db;
        this.env = env;
        reviewSeconds = env.getProperty("trade.worker.review-seconds", Integer.class, 300);
        if (reviewSeconds < 3) throw new IllegalArgumentException("Review interval must be at least three seconds");
    }

    private Snapshot snapshot(UUID id) {
        var result = db.sql("SELECT buyer_id,total,currency,expires_at FROM trade.purchase WHERE id=?")
                .param(id).query((rs, i) -> Snapshot.newBuilder().setPurchaseId(id.toString())
                        .setBuyerId(rs.getLong(1)).setAmount(rs.getLong(2)).setCurrency(rs.getString(3))
                        .setExpiresMs(rs.getTimestamp(4).getTime())).single();
        var shops = db.sql("SELECT shop_id,total FROM trade.shop_order WHERE purchase_id=? ORDER BY shop_id")
                .param(id).query((rs, i) -> Shop.newBuilder().setShopId(rs.getLong(1)).setAmount(rs.getLong(2))).list();
        for (var shop : shops) {
            shop.addAllItems(db.sql("""
                    SELECT reservation_id,sku_id,quantity,subtotal FROM trade.line
                     WHERE purchase_id=? AND shop_id=? ORDER BY sku_id
                    """).params(id, shop.getShopId()).query((rs, i) -> Item.newBuilder()
                            .setReservationId(rs.getString(1)).setSkuId(rs.getLong(2))
                            .setQuantity(rs.getInt(3)).setSubtotal(rs.getLong(4)).build()).list());
            result.addShops(shop);
        }
        return result.build();
    }

    private ManagedChannel connect() {
        String host = switch (env.getProperty("trade.payment.mode", "local")) {
            case "local" -> "127.0.0.1";
            case "container" -> "payment";
            default -> throw new IllegalArgumentException("Invalid payment mode");
        };
        return NettyChannelBuilder.forAddress(host, env.getProperty("trade.payment.port", Integer.class, 9091))
                .usePlaintext().disableRetry().intercept(RpcTracing.INSTANCE).build();
    }

    void pollDue() {
        checkNext(null);
    }

    void checkDue(TradeMapper.Purchase purchase) {
        checkNext(purchase.id());
    }

    private void checkNext(UUID requested) {
        // A DUE job may register after the result inbox committed. Resolve that row without an RPC.
        // Only transient REVIEWs are eligible for automatic retries. An explicit operator can still recheck.
        record Check(UUID id, int generation, boolean legacy, boolean resolved) {}
        var check = db.sql("""
                WITH candidate AS (
                    SELECT r.purchase_id, p.phase, p.payment_managed, p.phase <> 'AWAITING_PAYMENT' AS resolved
                      FROM trade.payment_review r JOIN trade.purchase p ON p.id=r.purchase_id
                     WHERE r.status <> 'RESOLVED' AND (:automatic OR p.id=:purchase)
                       AND (p.phase IN ('PAID','CLOSING','CLOSED') OR
                            (p.phase='AWAITING_PAYMENT' AND p.expires_at<=now()
                             AND (r.retry_at IS NULL OR r.retry_at<=now())
                             AND (NOT :automatic OR r.status='PENDING_CHECK'
                                  OR (r.status='REVIEW' AND r.last_result IN ('UNKNOWN','PENDING')))))
                     ORDER BY COALESCE(r.retry_at,r.registered_at), r.purchase_id
                     LIMIT 1 FOR UPDATE OF r SKIP LOCKED
                )
                UPDATE trade.payment_review r
                   SET attempts=CASE WHEN c.resolved THEN attempts ELSE attempts+1 END,
                       retry_at=CASE WHEN NOT c.resolved THEN clock_timestamp()+interval '30 seconds' END,
                       status=CASE WHEN c.resolved THEN 'RESOLVED' ELSE status END,
                       last_result=CASE WHEN c.resolved THEN c.phase ELSE last_result END
                  FROM candidate c WHERE r.purchase_id=c.purchase_id
                RETURNING r.purchase_id, r.attempts, NOT c.payment_managed, c.resolved
                """).param("automatic", requested == null).param("purchase", requested, java.sql.Types.OTHER)
                .query((rs, i) -> new Check(rs.getObject(1, UUID.class), rs.getInt(2),
                        rs.getBoolean(3), rs.getBoolean(4))).optional();
        if (check.isEmpty() || check.get().resolved()) {
            if (requested != null) LOG.info("payment-check purchase={} skipped", requested);
            return;
        }
        // The claim has committed. The generation fences writes after a worker restart.
        var id = check.get().id();
        int generation = check.get().generation();
        var request = ExpireRequest.newBuilder().setSnapshot(snapshot(id)).setLegacy(check.get().legacy()).build();
        var channel = connect();
        Status result;
        try {
            var reply = PaymentsGrpc.newBlockingStub(channel).withDeadlineAfter(10, TimeUnit.SECONDS).expire(request);
            result = reply.getStatus();
            if (result == Status.PAID || result == Status.CLOSED) {
                var op = reply.getOperation();
                if (!id.toString().equals(op.getPurchaseId()) || op.getAmount() != request.getSnapshot().getAmount()
                        || !op.getCurrency().equals(request.getSnapshot().getCurrency()) || op.getAttemptId().isBlank()) {
                    result = Status.CONFLICT;
                }
            }
        } catch (StatusRuntimeException failure) {
            result = Status.UNKNOWN;
            LOG.warn("payment-check purchase={} transport={}", id, failure.getStatus().getCode());
        } finally {
            channel.shutdownNow();
        }
        String state = switch (result) {
            case PAID, CLOSED -> "WAITING_RESULT";
            case REVIEW, CONFLICT -> "REVIEW";
            default -> generation >= 3 ? "REVIEW" : "PENDING_CHECK";
        };
        int firstDelay = Math.min(10, Math.max(1, reviewSeconds / 4));
        int nextDelay = Math.min(30, reviewSeconds / 2 + 1);
        int delay = state.equals("PENDING_CHECK") ? (generation == 1 ? firstDelay : nextDelay) : reviewSeconds;
        db.sql("""
                UPDATE trade.payment_review SET status=?,last_result=?,retry_at=clock_timestamp()+?*interval '1 second'
                 WHERE purchase_id=? AND attempts=? AND status<>'RESOLVED' AND retry_at>clock_timestamp()
                """).params(state, result.name(), delay, id, generation).update();
        LOG.info("payment-check purchase={} generation={} outcome={} state={}", id, generation, result, state);
    }

    void execute(String action, TradeMapper.Purchase purchase) {
        boolean refund = action.endsWith("refund");
        var reply = invoke(action, purchase, env.getProperty("trade.payment-key", ""),
                refund ? env.getRequiredProperty("trade.shop", Long.class) : 0L,
                refund ? env.getRequiredProperty("trade.refund-key") : "");
        LOG.info("{}", result(action, purchase.id(), reply));
    }

    static String result(String action, UUID id, Outcome reply) {
        if (action.endsWith("refund")) {
            return "refund-result refund=" + reply.getOperation().getRefundId() + " status=" + reply.getStatus();
        }
        return "payment-result purchase=" + id + " attempt=" + reply.getOperation().getAttemptId()
                + " status=" + reply.getStatus();
    }

    Outcome invoke(String action, TradeMapper.Purchase purchase, String paymentKey, long shop, String refundKey) {
        var id = purchase.id();
        var key = AttemptKey.newBuilder().setPurchaseId(id.toString()).setKey(paymentKey).build();
        var channel = connect();
        try {
            var rpc = PaymentsGrpc.newBlockingStub(channel).withDeadlineAfter(10, TimeUnit.SECONDS);
            return switch (action) {
                case "pay" -> {
                    if (!purchase.phase().equals("AWAITING_PAYMENT") || key.getKey().isBlank()) {
                        throw new IllegalStateException("An awaiting purchase and payment key are required");
                    }
                    yield rpc.start(StartRequest.newBuilder().setSnapshot(snapshot(id)).setKey(key.getKey()).build());
                }
                case "query-pay" -> rpc.query(key);
                case "refund", "query-refund" -> refunds.request(id, shop, refundKey, action.equals("query-refund"), rpc);
                case "close-attempt" -> rpc.close(key);
                default -> throw new IllegalArgumentException("Invalid payment command");
            };
        } finally {
            channel.shutdownNow();
        }
    }
}
