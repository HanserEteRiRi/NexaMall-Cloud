package com.nexamall.trade;

import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import com.nexamall.payment.v1.AttemptKey;
import com.nexamall.payment.v1.ChannelGrpc;
import com.nexamall.payment.v1.ExpireRequest;
import com.nexamall.payment.v1.Item;
import com.nexamall.payment.v1.Operation;
import com.nexamall.payment.v1.Outcome;
import com.nexamall.payment.v1.Shop;
import com.nexamall.payment.v1.Snapshot;
import com.nexamall.payment.v1.StartRequest;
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
        int paymentPort;
        try (var socket = new java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))) {
            paymentPort = socket.getLocalPort();
        }
        channel = TradeProcessIT.start(postgres, "channel", "--channel.mode=local", "--channel.port=0",
                "--channel.payment.port=" + paymentPort);
        int port = channel.listening.get(45, TimeUnit.SECONDS);
        channelRpc = connect(port);
        payment = TradeProcessIT.start(postgres, "payment", "--payment.mode=local", "--payment.port=" + paymentPort,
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

    private static ChannelGrpc.ChannelBlockingStub simulator() {
        return ChannelGrpc.newBlockingStub(channelRpc).withDeadlineAfter(10, TimeUnit.SECONDS);
    }

    private static Item item(long sku, int qty, long total) {
        return Item.newBuilder().setSkuId(sku).setQuantity(qty).setSubtotal(total)
                .setReservationId(Ids.v7().toString()).build();
    }

    static StartRequest request(String key) {
        var snapshot = Snapshot.newBuilder().setBuyerId(7).setCurrency("JPY").setAmount(19500)
                .setExpiresMs(System.currentTimeMillis() + 900000).setPurchaseId(Ids.v7().toString())
                .addShops(Shop.newBuilder().setShopId(1).setAmount(12000)
                        .addItems(item(87, 1, 8000)).addItems(item(88, 2, 4000)))
                .addShops(Shop.newBuilder().setShopId(2).setAmount(7500).addItems(item(87, 1, 7500)));
        return StartRequest.newBuilder().setKey(key).setSnapshot(snapshot).build();
    }

    static AttemptKey ref(StartRequest request) {
        return AttemptKey.newBuilder().setPurchaseId(request.getSnapshot().getPurchaseId()).setKey(request.getKey()).build();
    }

    private static void race(Callable<Outcome> first, Callable<Outcome> second) throws Exception {
        try (var tasks = Executors.newVirtualThreadPerTaskExecutor()) {
            var one = tasks.submit(first);
            var two = tasks.submit(second);
            assertThat(one.get(25, TimeUnit.SECONDS)).isEqualTo(two.get(25, TimeUnit.SECONDS));
        }
    }

    @Test
    void concurrentReplayChargesOnlyOnceAndRejectsChangedSnapshot() throws Exception {
        var request = request("same");
        race(() -> payments().start(request), () -> payments().start(request));
        var open = payments().start(request);
        assertThat(open.getStatus()).isEqualTo(Status.PENDING);
        assertThat(UUID.fromString(open.getOperation().getAttemptId()).version()).isEqualTo(7);
        var changed = request.getSnapshot().toBuilder().setExpiresMs(request.getSnapshot().getExpiresMs() + 1);
        assertThat(payments().start(request.toBuilder().setSnapshot(changed).build()).getStatus()).isEqualTo(Status.CONFLICT);
        var another = request.toBuilder().setKey("second").build();
        assertThat(payments().start(another).getStatus()).isEqualTo(Status.BUSY);
        var paid = open.toBuilder().setStatus(Status.PAID).build();
        assertThat(simulator().decide(paid)).isEqualTo(paid);
        assertThat(payments().query(ref(request))).isEqualTo(paid);
        assertThat(payments().start(request)).isEqualTo(paid);
        assertThat(payments().start(another)).isEqualTo(paid);
        assertThat(payments().close(ref(request))).isEqualTo(paid);
        assertThat(bank.queryForObject("""
                SELECT amount FROM channel.payment_attempt WHERE purchase_id=? AND currency='JPY' AND status='PAID'
                """, Long.class, ref(request).getPurchaseId())).isEqualTo(19500L);
        assertThat(ledger.queryForObject("SELECT count(*) FROM payment.attempts WHERE purchase_id=?", Integer.class,
                ref(request).getPurchaseId())).isOne();
    }

    @Test
    void unknownRetainsAttemptAndOnlyClosedOrFailedAllowsAnother() {
        var first = request("lost");
        var open = payments().start(first);
        String id = ref(first).getPurchaseId();
        // Restore the post-commit/pre-response state of this isolated fixture.
        ledger.update("UPDATE payment.attempts SET status='UNKNOWN' WHERE purchase_id=?", id);
        var next = first.toBuilder().setKey("new").build();
        assertThat(payments().start(next).getStatus()).isEqualTo(Status.BUSY);
        assertThat(payments().start(first)).isEqualTo(open);
        assertThat(payments().close(ref(first)).getStatus()).isEqualTo(Status.CLOSED);
        var second = payments().start(next);
        assertThat(second.getStatus()).isEqualTo(Status.PENDING);
        assertThat(second.getOperation().getAttemptId()).isNotEqualTo(open.getOperation().getAttemptId());
        assertThat(simulator().decide(open.toBuilder().setStatus(Status.PAID).build()).getStatus()).isEqualTo(Status.CLOSED);
        simulator().decide(second.toBuilder().setStatus(Status.FAILED).build());
        assertThat(payments().query(ref(next)).getStatus()).isEqualTo(Status.FAILED);
        assertThat(payments().start(first.toBuilder().setKey("third").build()).getStatus()).isEqualTo(Status.PENDING);
        assertThat(bank.queryForObject("SELECT count(*) FROM channel.payment_attempt WHERE purchase_id=? AND status='PENDING'",
                Integer.class, id)).isOne();
    }

    @Test
    void duplicateNotificationsAndConcurrentQueryCommitOnePaidEvent() throws Exception {
        var request = request("callback");
        var pending = payments().start(request);
        var paid = simulator().decide(pending.toBuilder().setStatus(Status.PAID).build());
        assertThat(ledger.queryForObject("SELECT count(*) FROM payment.outbox WHERE purchase_id=?", Integer.class,
                ref(request).getPurchaseId())).isZero();
        var forged = paid.toBuilder().setOperation(paid.getOperation().toBuilder().setAmount(1)).build();
        assertThat(payments().observe(forged).getStatus()).isEqualTo(Status.CONFLICT);
        assertThat(payments().observe(paid.toBuilder().setOperation(paid.getOperation().toBuilder()
                .setCurrency("USD")).build()).getStatus()).isEqualTo(Status.CONFLICT);
        race(() -> payments().query(ref(request)), () -> simulator().sendNotice(paid.getOperation()));
        assertThat(simulator().sendNotice(paid.getOperation())).isEqualTo(paid);
        assertThat(payments().observe(pending)).isEqualTo(paid);
        assertThat(ledger.queryForObject("""
                SELECT count(*) FROM payment.outbox WHERE purchase_id=? AND event_type='PAID' AND amount=19500
                """, Integer.class, ref(request).getPurchaseId())).isOne();
    }

    static StartRequest ending(String key, long deadline) {
        var request = request(key);
        return request.toBuilder().setSnapshot(request.getSnapshot().toBuilder().setExpiresMs(deadline)).build();
    }

    static ExpireRequest expiry(StartRequest request) {
        return ExpireRequest.newBuilder().setSnapshot(request.getSnapshot()).build();
    }

    @Test
    void expiryIsFencedForNewPurchasesAndAmbiguousLegacyStaysUnderReview() {
        long past = System.currentTimeMillis() - 1000;
        var legacy = ending("legacy", past);
        assertThat(payments().expire(expiry(legacy).toBuilder().setLegacy(true).build()).getStatus())
                .isEqualTo(Status.REVIEW);
        assertThat(ledger.queryForObject("SELECT count(*) FROM payment.orders WHERE purchase_id=?", Integer.class,
                ref(legacy).getPurchaseId())).isZero();
        var fresh = ending("never", past);
        assertThat(payments().start(fresh).getStatus()).isEqualTo(Status.EXPIRED);
        var closed = payments().expire(expiry(fresh));
        assertThat(closed.getStatus()).isEqualTo(Status.CLOSED);
        assertThat(payments().expire(expiry(fresh))).isEqualTo(closed);
        assertThat(simulator().open(closed.getOperation())).isEqualTo(closed);
        assertThat(simulator().decide(closed.toBuilder().setStatus(Status.PAID).build())).isEqualTo(closed);
        assertThat(ledger.queryForObject("SELECT event_type FROM payment.outbox WHERE purchase_id=?", String.class,
                ref(fresh).getPurchaseId())).isEqualTo("CLOSED");
    }

    @Test
    void expiryRespectsBothChannelWinnersAndRecoversLostNotification() throws Exception {
        long end = System.currentTimeMillis() + 2500;
        var paidFirst = ending("pay-wins", end);
        var closedFirst = ending("close-wins", end);
        var contested = ending("battle", end);
        var paid = payments().start(paidFirst).toBuilder().setStatus(Status.PAID).build();
        var late = payments().start(closedFirst).toBuilder().setStatus(Status.PAID).build();
        var concurrent = payments().start(contested).toBuilder().setStatus(Status.PAID).build();
        assertThat(simulator().decide(paid)).isEqualTo(paid);
        assertThat(payments().expire(expiry(closedFirst)).getStatus()).isEqualTo(Status.PENDING);
        org.awaitility.Awaitility.await().until(() -> System.currentTimeMillis() > end);
        assertThat(payments().expire(expiry(paidFirst))).isEqualTo(paid);
        assertThat(payments().expire(expiry(closedFirst)).getStatus()).isEqualTo(Status.CLOSED);
        assertThat(simulator().decide(late).getStatus()).isEqualTo(Status.CLOSED);
        race(() -> payments().expire(expiry(contested)), () -> simulator().decide(concurrent));
        for (var request : new StartRequest[]{paidFirst, closedFirst, contested}) {
            String purchase = ref(request).getPurchaseId();
            String winner = bank.queryForObject("SELECT status FROM channel.payment_attempt WHERE purchase_id=?",
                    String.class, purchase);
            assertThat(winner).isIn("PAID", "CLOSED");
            assertThat(ledger.queryForObject("SELECT event_type FROM payment.outbox WHERE purchase_id=?",
                    String.class, purchase)).isEqualTo(winner);
            System.out.printf("M5.4 key=%s winner=%s%n", request.getKey(), winner);
        }
    }

    static Operation refundFor(Outcome paid, long shop) {
        return paid.getOperation().toBuilder().setRefundId(Ids.v7().toString()).setShopId(shop)
                .setAmount(shop == 1 ? 12000 : 7500).build();
    }

    private static Outcome charge(StartRequest request) {
        var pending = payments().start(request);
        var paid = simulator().decide(pending.toBuilder().setStatus(Status.PAID).build());
        assertThat(payments().query(ref(request))).isEqualTo(paid);
        return paid;
    }

    private static void balances(String purchase, int pending, int refunded) {
        assertThat(ledger.queryForObject("""
                SELECT refund_pending=? AND refunded=? AND amount=19500 FROM payment.orders WHERE purchase_id=?
                """, Boolean.class, pending, refunded, purchase)).isTrue();
        assertThat(ledger.queryForObject("""
                SELECT sum(refund_pending)=? AND sum(refunded)=? AND bool_and(refund_pending+refunded<=amount)
                  FROM payment.shop_limits WHERE purchase_id=?
                """, Boolean.class, pending, refunded, purchase)).isTrue();
    }

    @Test
    void sameShopReplayAndFailedRefundReleaseCreditOnlyOnce() throws Exception {
        var paid = charge(request("return-b"));
        var b = refundFor(paid, 2);
        var changed = b.toBuilder().setAmount(7501).build();
        assertThat(payments().refund(changed).getStatus()).isEqualTo(Status.CONFLICT);
        race(() -> payments().refund(b), () -> payments().refund(b));
        var pending = payments().refund(b);
        assertThat(pending.getStatus()).isEqualTo(Status.PENDING);
        assertThat(payments().refund(changed).getStatus()).isEqualTo(Status.CONFLICT);
        var retry = refundFor(paid, 2);
        assertThat(payments().refund(retry).getStatus()).isEqualTo(Status.CONFLICT);
        balances(b.getPurchaseId(), 7500, 0);
        var failure = simulator().decideRefund(pending.toBuilder().setStatus(Status.FAILED).build());
        assertThat(failure.getStatus()).isEqualTo(Status.FAILED);
        race(() -> payments().queryRefund(b), () -> simulator().sendNotice(b));
        assertThat(payments().refund(b)).isEqualTo(failure);
        balances(b.getPurchaseId(), 0, 0);
        assertThat(payments().refund(retry).getStatus()).isEqualTo(Status.PENDING);
        assertThat(simulator().sendNotice(b)).isEqualTo(failure);
        balances(b.getPurchaseId(), 7500, 0);
        assertThat(ledger.queryForObject("SELECT count(*) FROM payment.outbox WHERE purchase_id=? AND event_type='FAILED'",
                Integer.class, b.getPurchaseId())).isOne();
    }

    @Test
    void bothShopsCanRefundInParallelWithoutReopeningPayment() throws Exception {
        var request = request("both-shops");
        var paid = charge(request);
        var a = refundFor(paid, 1);
        var b = refundFor(paid, 2);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = pool.submit(() -> payments().refund(a));
            var second = pool.submit(() -> payments().refund(b));
            var pendingA = first.get(15, TimeUnit.SECONDS);
            var pendingB = second.get(15, TimeUnit.SECONDS);
            assertThat(pendingA.getStatus()).isEqualTo(Status.PENDING);
            assertThat(pendingB.getStatus()).isEqualTo(Status.PENDING);
            balances(a.getPurchaseId(), 19500, 0);
            var returnedA = simulator().decideRefund(pendingA.toBuilder().setStatus(Status.REFUNDED).build());
            var returnedB = simulator().decideRefund(pendingB.toBuilder().setStatus(Status.REFUNDED).build());
            assertThat(payments().observe(returnedB.toBuilder().setOperation(b.toBuilder().setCurrency("USD")).build())
                    .getStatus()).isEqualTo(Status.CONFLICT);
            assertThat(payments().observe(returnedB.toBuilder().setOperation(b.toBuilder().setAmount(1)).build())
                    .getStatus()).isEqualTo(Status.CONFLICT);
            balances(a.getPurchaseId(), 19500, 0);
            var noticeA = pool.submit(() -> simulator().sendNotice(a));
            var queryB = pool.submit(() -> payments().queryRefund(b));
            assertThat(noticeA.get(15, TimeUnit.SECONDS)).isEqualTo(returnedA);
            assertThat(queryB.get(15, TimeUnit.SECONDS)).isEqualTo(returnedB);
            assertThat(simulator().sendNotice(b)).isEqualTo(returnedB);
            assertThat(payments().observe(pendingA)).isEqualTo(returnedA);
        }
        balances(a.getPurchaseId(), 0, 19500);
        assertThat(payments().refund(refundFor(paid, 2)).getStatus()).isEqualTo(Status.CONFLICT);
        assertThat(payments().start(request.toBuilder().setKey("again").build())).isEqualTo(paid);
        assertThat(bank.queryForObject("SELECT amount FROM channel.payment_attempt WHERE purchase_id=? AND status='PAID'",
                Long.class, a.getPurchaseId())).isEqualTo(19500);
        assertThat(bank.queryForObject("SELECT sum(amount) FROM channel.refunds WHERE purchase_id=? AND status='REFUNDED'",
                Long.class, a.getPurchaseId())).isEqualTo(19500);
        assertThat(ledger.queryForObject("""
                SELECT count(DISTINCT refund_id) FROM payment.outbox WHERE purchase_id=? AND event_type='REFUNDED'
                """, Integer.class, a.getPurchaseId())).isEqualTo(2);
    }
}
