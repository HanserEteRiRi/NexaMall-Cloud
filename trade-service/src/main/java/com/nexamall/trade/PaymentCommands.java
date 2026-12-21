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
class PaymentCommands {
    private static final Logger LOG = LoggerFactory.getLogger(PaymentCommands.class);
    private final JdbcClient db;
    private final Environment env;

    private final RefundSaga refunds;

    PaymentCommands(JdbcClient db, Environment env, RefundSaga refunds) {
        this.refunds = refunds;
        this.db = db;
        this.env = env;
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
                .usePlaintext().disableRetry().build();
    }

    void checkDue(TradeMapper.Purchase purchase) {
        var id = purchase.id();
        if (!"AWAITING_PAYMENT".equals(purchase.phase())) {
            db.sql("""
                    UPDATE trade.payment_review SET status='RESOLVED',retry_at=NULL,last_result=?
                     WHERE purchase_id=? AND ? IN ('PAID','CLOSING','CLOSED')
                    """).params(purchase.phase(), id, purchase.phase()).update();
            return;
        }
        // Claim one verification without holding a transaction open across the payment RPC.
        record Check(int generation, boolean legacy) {}
        var check = db.sql("""
                UPDATE trade.payment_review r
                   SET attempts=attempts+1, retry_at=clock_timestamp()+interval '30 seconds'
                  FROM trade.purchase p
                 WHERE p.id=r.purchase_id AND p.id=? AND p.phase='AWAITING_PAYMENT' AND p.expires_at<=now()
                   AND r.status<>'RESOLVED' AND (r.retry_at IS NULL OR r.retry_at<=now())
                RETURNING r.attempts, NOT p.payment_managed
                """).param(id).query((rs, i) -> new Check(rs.getInt(1), rs.getBoolean(2))).optional();
        if (check.isEmpty()) {
            LOG.info("payment-check purchase={} skipped", id);
            return;
        }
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
        int delay = state.equals("PENDING_CHECK") ? (generation == 1 ? 10 : 30) : 300;
        db.sql("""
                UPDATE trade.payment_review SET status=?,last_result=?,retry_at=clock_timestamp()+?*interval '1 second'
                 WHERE purchase_id=? AND attempts=? AND status<>'RESOLVED'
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
