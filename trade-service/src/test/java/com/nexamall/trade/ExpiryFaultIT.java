package com.nexamall.trade;

import java.net.InetSocketAddress;
import java.util.concurrent.TimeUnit;

import com.nexamall.payment.v1.ChannelGrpc;
import com.nexamall.payment.v1.ExpireRequest;
import com.nexamall.payment.v1.Operation;
import com.nexamall.payment.v1.Outcome;
import com.nexamall.payment.v1.PaymentsGrpc;
import com.nexamall.payment.v1.StartRequest;
import com.nexamall.payment.v1.Status;
import com.nexamall.trade.TradeProcessIT.Child;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.StreamObserver;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import static com.nexamall.trade.PaymentProcessIT.ref;
import static com.nexamall.trade.PaymentProcessIT.request;
import static org.assertj.core.api.Assertions.assertThat;

class ExpiryFaultIT {
    private static EmbeddedPostgres postgres;
    private static JdbcTemplate ledger;
    private static JdbcTemplate bank;
    private static Child channel;
    private static Child payment;
    private static ManagedChannel bankRpc;
    private static ManagedChannel paymentRpc;
    private static Server proxy;
    private static final Faults faults = new Faults();

    @BeforeAll
    static void start() throws Exception {
        postgres = EmbeddedPostgres.start();
        ledger = TradeProcessIT.createDatabase(postgres, "payment");
        bank = TradeProcessIT.createDatabase(postgres, "channel");
        channel = TradeProcessIT.start(postgres, "channel", "--channel.mode=local", "--channel.port=0");
        bankRpc = connect(channel.listening.get(45, TimeUnit.SECONDS));
        proxy = NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1", 0))
                .addService(faults).build().start();
        payment = TradeProcessIT.start(postgres, "payment", "--payment.mode=local", "--payment.port=0",
                "--payment.channel.port=" + proxy.getPort());
        paymentRpc = connect(payment.listening.get(45, TimeUnit.SECONDS));
    }

    @AfterAll
    static void stop() throws Exception {
        try (var db = postgres; var simulator = channel; var service = payment) {
            if (paymentRpc != null) paymentRpc.shutdownNow();
            if (proxy != null) proxy.shutdownNow();
            if (bankRpc != null) bankRpc.shutdownNow();
        }
    }

    private static ManagedChannel connect(int port) {
        return NettyChannelBuilder.forAddress("127.0.0.1", port).usePlaintext().disableRetry().build();
    }

    private static ChannelGrpc.ChannelBlockingStub simulator() {
        return ChannelGrpc.newBlockingStub(bankRpc).withDeadlineAfter(5, TimeUnit.SECONDS);
    }

    private static PaymentsGrpc.PaymentsBlockingStub payments() {
        return PaymentsGrpc.newBlockingStub(paymentRpc).withDeadlineAfter(10, TimeUnit.SECONDS);
    }

    private static final class Faults extends ChannelGrpc.ChannelImplBase {
        volatile String delayOpen;
        volatile String loseClose;
        volatile String offline;
        volatile Operation queued;
        volatile Outcome dropped;

        @Override
        public void refund(Operation op, StreamObserver<Outcome> observer) {
            simulator().refund(op);
            observer.onError(io.grpc.Status.UNAVAILABLE.asRuntimeException());
        }

        @Override
        public void queryRefund(Operation op, StreamObserver<Outcome> observer) {
            reply(observer, simulator().queryRefund(op));
        }

        @Override
        public void open(Operation op, StreamObserver<Outcome> observer) {
            if (op.getPurchaseId().equals(delayOpen)) {
                // Retain the actual packet beyond the lifetime of the caller's RPC.
                queued = op;
                observer.onError(io.grpc.Status.DEADLINE_EXCEEDED.asRuntimeException());
            } else {
                reply(observer, simulator().open(op));
            }
        }

        @Override
        public void query(Operation op, StreamObserver<Outcome> observer) {
            if (op.getPurchaseId().equals(offline)) {
                observer.onError(io.grpc.Status.UNAVAILABLE.asRuntimeException());
            } else {
                reply(observer, simulator().query(op));
            }
        }

        @Override
        public void close(Operation op, StreamObserver<Outcome> observer) {
            if (op.getPurchaseId().equals(offline)) {
                observer.onError(io.grpc.Status.UNAVAILABLE.asRuntimeException());
                return;
            }
            Outcome result = simulator().close(op);
            if (op.getPurchaseId().equals(loseClose)) {
                dropped = result;
                observer.onError(io.grpc.Status.UNAVAILABLE.asRuntimeException());
            } else {
                reply(observer, result);
            }
        }

        private static void reply(StreamObserver<Outcome> observer, Outcome result) {
            observer.onNext(result);
            observer.onCompleted();
        }
    }

    @Test
    void lostRefundReplyKeepsCreditUntilQueryResolvesIt() {
        var request = request("lost-refund");
        var pending = payments().start(request);
        var paid = simulator().decide(pending.toBuilder().setStatus(Status.PAID).build());
        assertThat(payments().query(ref(request))).isEqualTo(paid);
        var op = PaymentProcessIT.refundFor(paid, 2);
        assertThat(payments().refund(op).getStatus()).isEqualTo(Status.UNKNOWN);
        assertThat(payments().refund(PaymentProcessIT.refundFor(paid, 2)).getStatus()).isEqualTo(Status.CONFLICT);
        var returned = simulator().decideRefund(Outcome.newBuilder().setOperation(op).setStatus(Status.REFUNDED).build());
        assertThat(returned.getStatus()).isEqualTo(Status.REFUNDED);
        assertThat(ledger.queryForObject("SELECT refund_pending FROM payment.orders WHERE purchase_id=?",
                Long.class, op.getPurchaseId())).isEqualTo(7500);
        assertThat(payments().queryRefund(op)).isEqualTo(returned);
        assertThat(payments().refund(op)).isEqualTo(returned);
        assertThat(ledger.queryForObject("SELECT refund_pending=0 AND refunded=7500 FROM payment.orders WHERE purchase_id=?",
                Boolean.class, op.getPurchaseId())).isTrue();
        assertThat(bank.queryForObject("SELECT count(*) FROM channel.refunds WHERE purchase_id=?",
                Integer.class, op.getPurchaseId())).isOne();
    }

    private static StartRequest until(String key, long deadline) {
        var start = request(key).toBuilder();
        start.getSnapshotBuilder().setExpiresMs(deadline);
        return start.build();
    }

    private static Status expire(StartRequest start) {
        return payments().expire(ExpireRequest.newBuilder().setSnapshot(start.getSnapshot()).build()).getStatus();
    }

    private static void check(StartRequest start, String channelStatus, String... events) {
        String purchase = ref(start).getPurchaseId();
        assertThat(bank.queryForList("SELECT status FROM channel.payment_attempt WHERE purchase_id=?",
                String.class, purchase)).containsExactly(channelStatus);
        assertThat(ledger.queryForList("SELECT event_type FROM payment.outbox WHERE purchase_id=?",
                String.class, purchase)).containsExactly(events);
    }

    @Test
    void onlyEvidenceOfClosureAllowsAnExpiryEvent() throws Exception {
        long deadline = System.currentTimeMillis() + 5000;
        var late = until("late-open", deadline);
        var lost = until("lost-close", deadline);
        var outage = until("outage", deadline);
        faults.delayOpen = ref(late).getPurchaseId();
        faults.loseClose = ref(lost).getPurchaseId();
        assertThat(payments().start(lost).getStatus()).isEqualTo(Status.PENDING);
        var pending = payments().start(outage);
        assertThat(pending.getStatus()).isEqualTo(Status.PENDING);
        faults.offline = ref(outage).getPurchaseId();
        assertThat(payments().start(late).getStatus()).isEqualTo(Status.UNKNOWN);
        assertThat(faults.queued).isNotNull();
        assertThat(simulator().query(faults.queued).getStatus()).isEqualTo(Status.NOT_FOUND);
        Thread.sleep(Math.max(0, deadline + 20 - System.currentTimeMillis()));

        assertThat(expire(lost)).isIn(Status.UNKNOWN, Status.REVIEW);
        assertThat(faults.dropped.getStatus()).isEqualTo(Status.CLOSED);
        check(lost, "CLOSED");
        faults.loseClose = null;
        assertThat(expire(lost)).isEqualTo(Status.CLOSED);
        assertThat(expire(lost)).isEqualTo(Status.CLOSED);
        check(lost, "CLOSED", "CLOSED");

        assertThat(expire(late)).isEqualTo(Status.CLOSED);
        check(late, "CLOSED", "CLOSED");
        var delivered = simulator().open(faults.queued);
        assertThat(delivered.getOperation()).isEqualTo(faults.queued);
        assertThat(delivered.getStatus()).isEqualTo(Status.CLOSED);
        assertThat(simulator().decide(delivered.toBuilder().setStatus(Status.PAID).build())).isEqualTo(delivered);
        check(late, "CLOSED", "CLOSED");

        for (int i = 0; i < 3; i++) {
            assertThat(expire(outage)).isIn(Status.UNKNOWN, Status.REVIEW);
            check(outage, "PENDING");
        }
        // During the partition a charge can still succeed. Recovery must discover it.
        assertThat(simulator().decide(pending.toBuilder().setStatus(Status.PAID).build()).getStatus())
                .isEqualTo(Status.PAID);
        assertThat(expire(outage)).isIn(Status.UNKNOWN, Status.REVIEW);
        check(outage, "PAID");
        faults.offline = null;
        assertThat(expire(outage)).isEqualTo(Status.PAID);
        assertThat(expire(outage)).isEqualTo(Status.PAID);
        check(outage, "PAID", "PAID");
    }
}
