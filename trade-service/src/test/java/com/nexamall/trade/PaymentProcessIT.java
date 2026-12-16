package com.nexamall.trade;

import java.util.concurrent.TimeUnit;

import com.nexamall.payment.v1.Operation;
import com.nexamall.payment.v1.PaymentsGrpc;
import com.nexamall.payment.v1.Status;
import com.nexamall.trade.TradeProcessIT.Child;
import io.grpc.ManagedChannel;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;

class PaymentProcessIT {
    private static EmbeddedPostgres postgres;
    private static JdbcTemplate ledger;
    private static JdbcTemplate bank;
    private static Child channel;
    private static Child payment;
    private static ManagedChannel paymentRpc;
    private static ManagedChannel channelRpc;

    @BeforeAll
    static void startServices() throws Exception {
        postgres = EmbeddedPostgres.start();
        ledger = TradeProcessIT.createDatabase(postgres, "payment");
        bank = TradeProcessIT.createDatabase(postgres, "channel");
        channel = TradeProcessIT.start(postgres, "channel", "--channel.mode=local", "--channel.port=0");
        int port = channel.listening.get(45, TimeUnit.SECONDS);
        channelRpc = connect(port);
        payment = TradeProcessIT.start(postgres, "payment", "--payment.mode=local", "--payment.port=0",
                "--payment.channel.port=" + port);
        paymentRpc = connect(payment.listening.get(45, TimeUnit.SECONDS));
    }

    private static ManagedChannel connect(int port) {
        return NettyChannelBuilder.forAddress("127.0.0.1", port).usePlaintext().disableRetry().build();
    }

    private static PaymentsGrpc.PaymentsBlockingStub payments() {
        return PaymentsGrpc.newBlockingStub(paymentRpc).withDeadlineAfter(10, TimeUnit.SECONDS);
    }

    @AfterAll
    static void stopServices() throws Exception {
        try (var db = postgres; var simulator = channel; var service = payment) {
            if (paymentRpc != null) paymentRpc.shutdownNow();
            if (channelRpc != null) channelRpc.shutdownNow();
        }
    }

    @Test
    void independentServicesQueryViaTcpAndCannotConnectToEachOthersDatabases() {
        assertThat(channel.process.pid()).isNotEqualTo(payment.process.pid());
        for (var db : new JdbcTemplate[]{bank, ledger}) {
            String own = db == bank ? "channel" : "payment";
            String other = db == bank ? "payment" : "channel";
            assertThat(db.queryForObject("SELECT current_user", String.class)).isEqualTo(own + "_app");
            assertThat(db.queryForObject("SELECT has_database_privilege(?, 'CONNECT')", Boolean.class, other)).isFalse();
            assertThat(db.queryForObject("SELECT count(*) FROM flyway_schema_history WHERE success", Long.class)).isPositive();
        }
        var op = Operation.newBuilder().setPurchaseId(Ids.v7().toString()).setAttemptId(Ids.v7().toString())
                .setAmount(19500).setCurrency("JPY").build();
        assertThat(payments().probe(op).getStatus()).isEqualTo(Status.NOT_FOUND);
        bank.update("INSERT INTO channel.payment_attempt (purchase_id,attempt_id,amount,currency,status) VALUES (?,?,?,?,'PENDING')",
                op.getPurchaseId(), op.getAttemptId(), op.getAmount(), op.getCurrency());
        assertThat(payments().probe(op).getStatus()).isEqualTo(Status.PENDING);
        assertThat(payments().probe(op.toBuilder().setAmount(1).build()).getStatus()).isEqualTo(Status.CONFLICT);
        System.out.printf("M5.1 paymentPid=%d channelPid=%d probe=NOT_FOUND/PENDING/CONFLICT%n",
                payment.process.pid(), channel.process.pid());
    }
}
