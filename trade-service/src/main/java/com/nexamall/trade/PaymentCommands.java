package com.nexamall.trade;

import java.util.UUID;
import java.util.concurrent.TimeUnit;

import com.nexamall.payment.v1.AttemptKey;
import com.nexamall.payment.v1.Item;
import com.nexamall.payment.v1.Outcome;
import com.nexamall.payment.v1.PaymentsGrpc;
import com.nexamall.payment.v1.Shop;
import com.nexamall.payment.v1.Snapshot;
import com.nexamall.payment.v1.StartRequest;
import io.grpc.ManagedChannel;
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

    PaymentCommands(JdbcClient db, Environment env) {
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

    void execute(String action, TradeMapper.Purchase purchase) {
        var id = purchase.id();
        var key = AttemptKey.newBuilder().setPurchaseId(id.toString())
                .setKey(env.getProperty("trade.payment-key", "")).build();
        var channel = connect();
        try {
            var rpc = PaymentsGrpc.newBlockingStub(channel).withDeadlineAfter(10, TimeUnit.SECONDS);
            Outcome reply = switch (action) {
                case "pay" -> {
                    if (!purchase.phase().equals("AWAITING_PAYMENT") || key.getKey().isBlank()) {
                        throw new IllegalStateException("An awaiting purchase and payment key are required");
                    }
                    yield rpc.start(StartRequest.newBuilder().setSnapshot(snapshot(id)).setKey(key.getKey()).build());
                }
                case "query-pay" -> rpc.query(key);
                case "close-attempt" -> rpc.close(key);
                default -> throw new IllegalArgumentException("Invalid payment command");
            };
            LOG.info("payment-result purchase={} attempt={} status={}", id,
                    reply.getOperation().getAttemptId(), reply.getStatus());
        } finally {
            channel.shutdownNow();
        }
    }
}
