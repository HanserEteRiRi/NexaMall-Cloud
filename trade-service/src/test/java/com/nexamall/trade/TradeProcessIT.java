package com.nexamall.trade;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import com.nexamall.inventory.v1.InventoryReservationsGrpc;
import com.nexamall.inventory.v1.ReservationRequest;
import com.nexamall.inventory.v1.Result;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

class TradeProcessIT {
    private static EmbeddedPostgres postgres;
    private static Child inventory;
    private static JdbcTemplate stockDb;
    private static JdbcTemplate tradeDb;
    private static int port;

    @BeforeAll
    static void startServices() throws Exception {
        postgres = EmbeddedPostgres.start();
        stockDb = createDatabase("inventory");
        tradeDb = createDatabase("trade");
        inventory = start("inventory", "--inventory.grpc.mode=local", "--inventory.grpc.port=0");
        port = inventory.listening.get(45, TimeUnit.SECONDS);
        try (var init = trade(port, "--trade.action=find", "--trade.reservation=019b1234-0001-7000-8000-000000000002")) {
            init.success();
        }
    }

    @BeforeEach
    void clearTemporaryDatabases() {
        tradeDb.execute("TRUNCATE trade.refund_line, trade.refund, trade.line, trade.shop_order, trade.purchase, trade.work, trade.outbox, trade.payment_review");
        stockDb.execute("TRUNCATE inventory_restock, inventory_reservation, inventory");
    }

    private static Child checkout(int target, String action, long buyer, String key, String items) throws IOException {
        return trade(target, "--trade.action=" + action, "--trade.buyer=" + buyer, "--trade.key=" + key,
                "--trade.items=" + items);
    }

    private static final String BASKET = "1:87:1,1:88:2,2:87:1";

    @Test
    void concurrentPreparationBindsBuyerKeyAndSnapshotsPerShop() throws Exception {
        try (var first = checkout(port, "prepare", 7, "one", BASKET);
             var second = checkout(port, "prepare", 7, "one", "2:87:1,1:88:1,1:87:1,1:88:1")) {
            String log = first.success();
            String replay = second.success();
            UUID id = tradeDb.queryForObject("SELECT id FROM trade.purchase", UUID.class);
            assertThat(id.version()).isEqualTo(7);
            assertThat(callTrace(log)).isNotEqualTo(callTrace(replay)).isNotEqualTo(id);
            assertThat(log).contains("purchase=" + id + " result=PREPARING");
            assertThat(replay).contains("purchase=" + id + " result=PREPARING");
            System.out.printf("M3.2 concurrent tradePids=%d,%d purchase=%s%n",
                    first.process.pid(), second.process.pid(), id);
        }
        assertThat(tradeDb.queryForObject("""
                SELECT total FROM trade.purchase WHERE currency='JPY' AND expires_at IS NULL
                   AND total=(SELECT sum(total) FROM trade.shop_order)
                   AND total=(SELECT sum(subtotal) FROM trade.line)
                """, Long.class)).isEqualTo(19500);
        assertThat(tradeDb.queryForList("SELECT total FROM trade.shop_order ORDER BY shop_id", Long.class))
                .containsExactly(12000L, 7500L);
        assertThat(tradeDb.queryForList("SELECT unit_price FROM trade.line ORDER BY shop_id,sku_id", Long.class))
                .containsExactly(8000L, 2000L, 7500L);
        List<UUID> reservations = tradeDb.queryForList("SELECT reservation_id FROM trade.line WHERE state='NEW'", UUID.class);
        assertThat(reservations).hasSize(3).doesNotHaveDuplicates().allMatch(r -> r.version() == 7 && r.variant() == 2);
        try (var conflict = checkout(port, "prepare", 7, "one", "1:87:2");
             var other = checkout(port, "prepare", 8, "one", "1:87:2")) {
            assertThat(conflict.success()).contains("result=PARAMETER_CONFLICT");
            assertThat(other.success()).contains("result=PREPARING");
        }
        assertThat(tradeDb.queryForList("SELECT total FROM trade.purchase ORDER BY buyer_id", Long.class))
                .containsExactly(19500L, 16000L);
        assertThat(tradeDb.queryForList("""
                SELECT reservation_id FROM trade.line JOIN trade.purchase ON purchase_id=id WHERE buyer_id=7
                """, UUID.class)).containsExactlyInAnyOrderElementsOf(reservations);
        assertThat(stockDb.queryForObject("SELECT count(*) FROM inventory_reservation", Integer.class)).isZero();
    }

    private static void seed(int secondShop) {
        stockDb.update("INSERT INTO inventory VALUES (1,87,10,0),(1,88,5,0),(2,87,?,0),(3,87,9,0)", secondShop);
    }

    private static String submit(int target, String key, String items) throws Exception {
        try (var child = checkout(target, "submit", 7, key, items)) {
            return child.success();
        }
    }

    private static void balances(String... expected) {
        assertThat(stockDb.queryForList("""
                SELECT available || '/' || reserved FROM inventory ORDER BY shop_id,sku_id
                """, String.class)).containsExactly(expected);
    }

    private static List<String> states() {
        return tradeDb.queryForList("SELECT state FROM trade.line ORDER BY shop_id,sku_id", String.class);
    }

    @Test
    void unknownOutcomeRetriesSameIdThenReplayPreservesDeadline() throws Exception {
        seed(2);
        try (var silent = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            assertThat(submit(silent.getLocalPort(), "retry", BASKET))
                    .contains("status=DEADLINE_EXCEEDED", "result=PREPARING");
        }
        assertThat(lastFailure()).isEqualTo("VERIFY/DEADLINE_EXCEEDED");
        assertThat(states()).containsExactly("UNKNOWN", "NEW", "NEW");
        assertThat(tradeDb.queryForObject("SELECT expires_at IS NULL FROM trade.purchase", Boolean.class)).isTrue();
        UUID id = tradeDb.queryForObject("SELECT id FROM trade.purchase", UUID.class);
        UUID first = tradeDb.queryForObject("SELECT reservation_id FROM trade.line WHERE state='UNKNOWN'", UUID.class);
        assertThat(submit(port, "retry", BASKET)).contains("method=Find reservation=" + first,
                "method=Reserve reservation=" + first, "purchase=" + id + " result=AWAITING_PAYMENT");
        assertThat(states()).containsExactly("RESERVED", "RESERVED", "RESERVED");
        String expiry = tradeDb.queryForObject("SELECT expires_at::text FROM trade.purchase", String.class);
        assertThat(expiry).isNotBlank();
        assertThat(submit(port, "retry", BASKET)).contains("result=AWAITING_PAYMENT").doesNotContain("trade-rpc");
        assertThat(tradeDb.queryForObject("SELECT expires_at::text FROM trade.purchase", String.class)).isEqualTo(expiry);
        assertThat(stockDb.queryForList("SELECT reservation_id FROM inventory_reservation", UUID.class))
                .containsExactlyInAnyOrderElementsOf(tradeDb.queryForList("SELECT reservation_id FROM trade.line", UUID.class));
        balances("9/1", "3/2", "1/1", "9/0");
        System.out.printf("M3.3 purchase=%s retry=%s expires=%s%n", id, first, expiry);
    }

    private static String resume(int target, String action, String key) throws Exception {
        try (var child = trade(target, "--trade.action=" + action, "--trade.buyer=7", "--trade.key=" + key)) {
            return child.success();
        }
    }

    @Test
    void shortageReleasesBothLinesAndOnlyANewKeyCanReconfirm() throws Exception {
        seed(0);
        String remaining = "1:87:1,1:88:2";
        assertThat(submit(port, "old", BASKET)).contains("result=SHORTAGE", "shortage=2:87:1 remaining=" + remaining);
        assertThat(states()).containsExactly("RELEASED", "RELEASED", "REJECTED");
        noEventsOrTasks();
        assertThat(tradeDb.queryForObject("SELECT expires_at IS NULL FROM trade.purchase", Boolean.class)).isTrue();
        balances("10/0", "5/0", "0/0", "9/0");
        assertThat(submit(port, "old", remaining)).contains("result=PARAMETER_CONFLICT").doesNotContain("trade-rpc");
        assertThat(submit(port, "new", remaining)).contains("result=AWAITING_PAYMENT");
        assertThat(resume(port, "recover", "old")).contains("result=SHORTAGE").doesNotContain("trade-rpc");
        assertThat(stockDb.queryForList("SELECT status FROM inventory_reservation", String.class))
                .containsExactlyInAnyOrder("RELEASED", "RELEASED", "REJECTED", "RESERVED", "RESERVED");
        balances("9/1", "3/2", "0/0", "9/0");
    }

    @Test
    void explicitAbandonmentSurvivesFailedCancelAndFencesUnknownAttempt() throws Exception {
        seed(2);
        try (var silent = new ServerSocket(0, 2, InetAddress.getByName("127.0.0.1"))) {
            assertThat(submit(silent.getLocalPort(), "stop", BASKET)).contains("result=PREPARING");
            assertThat(resume(silent.getLocalPort(), "abandon", "stop")).contains("result=CANCELLING");
        }
        assertThat(states()).containsExactly("CANCELLING", "NEW", "NEW");
        UUID id = tradeDb.queryForObject("SELECT reservation_id FROM trade.line WHERE state='CANCELLING'", UUID.class);
        assertThat(resume(port, "recover", "stop")).contains("method=Cancel reservation=" + id, "result=ABANDONED");
        assertThat(submit(port, "stop", BASKET)).contains("result=ABANDONED").doesNotContain("trade-rpc");
        assertThat(stockDb.queryForObject("""
                SELECT reservation_id FROM inventory_reservation
                 WHERE shop_id=1 AND sku_id=87 AND quantity=1 AND status='CANCELLED'
                """, UUID.class)).isEqualTo(id);
        assertThat(states()).containsExactly("CANCELLED", "NEW", "NEW");
        balances("10/0", "5/0", "2/0", "9/0");
        System.out.printf("M3.4 recovered Cancel reservation=%s%n", id);
    }

    private static UUID verifySingleCheckout() {
        UUID purchase = tradeDb.queryForObject("SELECT id FROM trade.purchase", UUID.class);
        assertThat(tradeDb.queryForObject("SELECT count(*) FROM trade.shop_order", Integer.class)).isEqualTo(2);
        assertThat(states()).containsExactly("RESERVED", "RESERVED", "RESERVED");
        assertThat(stockDb.queryForList("SELECT reservation_id FROM inventory_reservation WHERE status='RESERVED'", UUID.class))
                .containsExactlyInAnyOrderElementsOf(tradeDb.queryForList("SELECT reservation_id FROM trade.line", UUID.class));
        balances("9/1", "3/2", "1/1", "9/0");
        assertThat(purchase.version()).isEqualTo(7);
        return purchase;
    }

    @Test
    void faultLostReplyIsReconciledByFind() throws Exception {
        seed(2);
        try (var relay = new FaultRelay(port, FaultRelay.Fault.DROP_RESPONSE)) {
            assertThat(submit(relay.port(), "lost", BASKET)).contains("status=UNAVAILABLE", "result=PREPARING");
            assertThat(relay.awaitCommit().getResult()).isEqualTo(Result.RESERVED);
            assertThat(lastFailure()).isEqualTo("TRANSIENT/UNAVAILABLE");
        }
        assertThat(states()).containsExactly("UNKNOWN", "NEW", "NEW");
        balances("9/1", "5/0", "2/0", "9/0");
        UUID first = stockDb.queryForObject("SELECT reservation_id FROM inventory_reservation", UUID.class);
        String logs = resume(port, "recover", "lost");
        UUID purchase = verifySingleCheckout();
        assertThat(inventory.output.toString()).contains("trace=" + callTrace(logs) + " method=Find");
        assertThat(logs).contains("method=Find reservation=" + first, "purchase=" + purchase + " result=AWAITING_PAYMENT")
                .doesNotContain("method=Reserve reservation=" + first);
        System.out.printf("M3.5 lost response purchase=%s reconciled=%s%n", purchase, first);
    }

    @Test
    void faultDelayedRequestCannotUndoExplicitCancellation() throws Exception {
        seed(2);
        try (var relay = new FaultRelay(port, FaultRelay.Fault.DELAY_REQUEST)) {
            assertThat(submit(relay.port(), "delayed", BASKET)).contains("result=PREPARING");
            assertThat(resume(port, "abandon", "delayed")).contains("result=ABANDONED");
            assertThat(relay.deliverLate().getResult()).isEqualTo(Result.CANCELLED);
        }
        assertThat(stockDb.queryForObject("SELECT status FROM inventory_reservation", String.class)).isEqualTo("CANCELLED");
        assertThat(states()).containsExactly("CANCELLED", "NEW", "NEW");
        balances("10/0", "5/0", "2/0", "9/0");
    }

    private static void interruptAfterCommit(FaultRelay.Fault fault, Result expected) throws Exception {
        try (var relay = new FaultRelay(port, fault);
             var caller = checkout(relay.port(), "submit", 7, "crash", BASKET)) {
            assertThat(relay.awaitCommit().getResult()).isEqualTo(expected);
            assertThat(caller.process.isAlive()).isTrue();
            caller.coverage.snapshot(caller.process);
            assertThat(caller.process.destroyForcibly().waitFor(10, TimeUnit.SECONDS)).isTrue();
            assertThat(caller.process.exitValue()).isNotZero();
            UUID purchase = tradeDb.queryForObject("SELECT id FROM trade.purchase", UUID.class);
            String stage = fault == FaultRelay.Fault.INVALID_SECOND_HOLD_RELEASE ? "M4.6" : "M3.5";
            System.out.printf("%s %s inventoryPid=%d killedTradePid=%d purchase=%s states=%s%n",
                    stage, fault, inventory.process.pid(), caller.process.pid(), purchase, states());
            assertThat(caller.output.toString()).contains("purchase=" + purchase).doesNotContain("trade-result");
        }
    }

    @Test
    void faultExitBeforeRecordingReserveResumesWithoutDuplicateStock() throws Exception {
        seed(2);
        interruptAfterCommit(FaultRelay.Fault.HOLD_RESERVE, Result.RESERVED);
        assertThat(states()).containsExactly("RESERVING", "NEW", "NEW");
        balances("9/1", "5/0", "2/0", "9/0");
        assertThat(resume(port, "recover", "crash")).contains("method=Find", "result=AWAITING_PAYMENT");
        verifySingleCheckout();
    }

    @Test
    void faultInterruptedCompensationResumesWithoutDoubleRelease() throws Exception {
        seed(0);
        interruptAfterCommit(FaultRelay.Fault.HOLD_RELEASE, Result.RELEASED);
        assertThat(states()).containsExactly("RELEASING", "RESERVED", "REJECTED");
        noEventsOrTasks();
        balances("10/0", "3/2", "0/0", "9/0");
        assertThat(resume(port, "recover", "crash")).contains("method=Release", "result=SHORTAGE");
        assertThat(resume(port, "recover", "crash")).contains("result=SHORTAGE").doesNotContain("trade-rpc");
        assertThat(states()).containsExactly("RELEASED", "RELEASED", "REJECTED");
        assertThat(stockDb.queryForList("SELECT status FROM inventory_reservation", String.class))
                .containsExactlyInAnyOrder("RELEASED", "RELEASED", "REJECTED");
        balances("10/0", "5/0", "0/0", "9/0");
    }

    @Test
    void faultSameKeySubmittersContendOnUncommittedClaim() throws Exception {
        seed(2);
        try (var gate = tradeDb.getDataSource().getConnection(); var statement = gate.createStatement()) {
            gate.setAutoCommit(false);
            // Hold the first writer after it wins the key, until the other INSERT is blocked on it.
            statement.execute("LOCK TABLE trade.shop_order IN SHARE MODE");
            try (var first = checkout(port, "submit", 7, "race", BASKET);
                 var second = checkout(port, "submit", 7, "race", BASKET)) {
                await().atMost(40, TimeUnit.SECONDS).until(() -> tradeDb.queryForObject("""
                        SELECT count(*) FROM pg_stat_activity
                         WHERE datname='trade' AND wait_event_type='Lock'
                           AND (query LIKE 'INSERT INTO trade.shop_order%' OR query LIKE 'INSERT INTO trade.purchase%')
                        """, Integer.class) == 2);
                gate.commit();
                String one = first.success();
                String two = second.success();
                UUID purchase = verifySingleCheckout();
                assertThat(one).contains("purchase=" + purchase + " result=AWAITING_PAYMENT");
                assertThat(two).contains("purchase=" + purchase + " result=AWAITING_PAYMENT");
                System.out.printf("M3.5 blocked writers=%d,%d purchase=%s%n", first.process.pid(), second.process.pid(), purchase);
            }
        }
    }

    private static UUID callTrace(String log) {
        var match = Pattern.compile("trade-result trace=([0-9a-f-]+)").matcher(log);
        assertThat(match.find()).as(log).isTrue();
        return UUID.fromString(match.group(1));
    }

    private static String lastFailure() {
        return tradeDb.queryForObject("SELECT last_failure FROM trade.line WHERE last_failure IS NOT NULL", String.class);
    }

    @Test
    void invalidParametersStopAutomaticAndManualReplay() throws Exception {
        seed(2);
        try (var relay = new FaultRelay(port, FaultRelay.Fault.INVALID)) {
            assertThat(submit(relay.port(), "bad", BASKET)).contains("result=CONFLICT");
        }
        assertThat(lastFailure()).isEqualTo("PERMANENT/INVALID_ARGUMENT");
        assertThat(resume(port, "recover", "bad")).contains("result=CONFLICT").doesNotContain("trade-rpc");
        balances("10/0", "5/0", "2/0", "9/0");
    }

    private static void noEventsOrTasks() {
        assertThat(tradeDb.queryForObject("SELECT count(*) FROM trade.outbox", Integer.class)).isZero();
        assertThat(tradeDb.queryForObject("SELECT count(*) FROM trade.work", Integer.class)).isZero();
    }

    @Test
    void outboxRollsBackWithTransitionAndReplaysOnce() throws Exception {
        seed(2);
        tradeDb.execute("ALTER TABLE trade.work ADD CONSTRAINT reject_tasks CHECK (kind <> 'DUE')");
        try (var child = checkout(port, "submit", 7, "atomic", BASKET)) {
            assertThat(child.process.waitFor(45, TimeUnit.SECONDS)).isTrue();
            child.reader.join(5000);
            assertThat(child.process.exitValue()).isNotZero();
            assertThat(child.output.toString()).contains("reject_tasks");
        } finally {
            tradeDb.execute("ALTER TABLE trade.work DROP CONSTRAINT reject_tasks");
        }
        noEventsOrTasks();
        assertThat(tradeDb.queryForObject("SELECT phase FROM trade.purchase WHERE expires_at IS NULL", String.class))
                .isEqualTo("PREPARING");
        assertThat(states()).containsExactly("RESERVED", "RESERVED", "RESERVED");
        assertThat(resume(port, "recover", "atomic")).contains("result=AWAITING_PAYMENT").doesNotContain("trade-rpc");
        UUID event = tradeDb.queryForObject("SELECT event_id FROM trade.outbox", UUID.class);
        assertThat(event.version()).isEqualTo(7);
        assertThat(submit(port, "atomic", BASKET)).contains("result=AWAITING_PAYMENT").doesNotContain("trade-rpc");
        UUID purchase = verifySingleCheckout();
        assertThat(event).isNotEqualTo(purchase);
        assertThat(tradeDb.queryForObject("""
                SELECT event_id FROM trade.outbox o JOIN trade.work w USING (purchase_id)
                 JOIN trade.purchase p ON p.id=o.purchase_id
                 WHERE w.kind='DUE' AND w.due_at=p.expires_at AND o.expires_at=p.expires_at
                   AND o.event_type=p.phase AND o.sequence_no=1
                """, UUID.class)).isEqualTo(event);
        assertThat(tradeDb.queryForList("SELECT kind FROM trade.work", String.class)).containsExactlyInAnyOrder("PUBLISH", "DUE");
        System.out.printf("M4.2 purchase=%s event=%s%n", purchase, event);
    }

    @Test
    void outboxUpgradeKeepsLegacyIdAndDeadlineWithoutLateNotification() {
        var legacy = createDatabase("upgrade");
        var flyway = org.flywaydb.core.Flyway.configure().dataSource(legacy.getDataSource());
        flyway.target("3").load().migrate();
        UUID id = UUID.randomUUID();
        legacy.update("""
                INSERT INTO trade.purchase VALUES (?,7,'old','1:87:1','JPY',8000,'AWAITING_PAYMENT',now()-interval '1 hour')
                """, id);
        org.flywaydb.core.Flyway.configure().dataSource(legacy.getDataSource()).load().migrate();
        assertThat(legacy.queryForObject("""
                SELECT id FROM trade.purchase JOIN trade.work ON id=purchase_id
                 WHERE kind='DUE' AND due_at=expires_at
                """, UUID.class)).isEqualTo(id);
        assertThat(legacy.queryForObject("SELECT count(*) FROM trade.outbox", Integer.class)).isZero();
    }

    private static void duePurchase() throws Exception {
        seed(2);
        assertThat(submit(port, "due", BASKET)).contains("result=AWAITING_PAYMENT");
        // Advance the fixture's deadline without waiting 15 minutes or changing the host clock.
        tradeDb.execute("UPDATE trade.purchase SET expires_at=now()-interval '1 second'");
        tradeDb.execute("UPDATE trade.work SET due_at=(SELECT expires_at FROM trade.purchase) WHERE kind='DUE'");
        tradeDb.execute("UPDATE trade.outbox SET expires_at=(SELECT expires_at FROM trade.purchase)");
    }

    private static String runDue() throws Exception {
        try (var worker = trade(port, "--trade.action=due")) {
            return worker.success();
        }
    }

    private static void waitForClaim(Child worker) {
        await().atMost(40, TimeUnit.SECONDS).until(() -> worker.output.toString().contains("local-checkpoint=claimed"));
    }

    private static void expireLease() {
        assertThat(tradeDb.update("""
                UPDATE trade.work SET lease_until=now()-interval '1 second' WHERE kind='DUE' AND state='LEASED'
                """)).isOne();
    }

    @Test
    void leaseCompetitionExitTakeoverAndLateWriterAreFenced() throws Exception {
        duePurchase();
        try (var old = trade(port, "--trade.action=due", "--trade.pause=claimed")) {
            waitForClaim(old);
            assertThat(runDue()).contains("work-empty");
            expireLease();
            try (var crashed = trade(port, "--trade.action=due", "--trade.pause=claimed")) {
                waitForClaim(crashed);
                crashed.coverage.snapshot(crashed.process);
                assertThat(crashed.process.destroyForcibly().waitFor(10, TimeUnit.SECONDS)).isTrue();
            }
            expireLease();
            assertThat(runDue()).contains("generation=3", "applied=1");
            old.process.getOutputStream().write(10);
            old.process.getOutputStream().flush();
            assertThat(old.success()).contains("generation=1", "applied=0");
        }
        assertThat(tradeDb.queryForObject("SELECT status FROM trade.payment_review", String.class)).isEqualTo("PENDING_CHECK");
        assertThat(tradeDb.queryForObject("SELECT generation FROM trade.work WHERE kind='DUE' AND state='DONE'", Long.class))
                .isEqualTo(3);
        assertThat(tradeDb.queryForObject("SELECT phase FROM trade.purchase", String.class)).isEqualTo("AWAITING_PAYMENT");
        verifySingleCheckout();
        System.out.println("M4.3 generation=3 pending=1 lateApplied=0");
    }

    @Test
    void leaseFailureBacksOffThenStopsForReview() throws Exception {
        duePurchase();
        tradeDb.execute("ALTER TABLE trade.payment_review ADD CONSTRAINT fail_check CHECK (false)");
        try {
            for (int generation = 1; generation <= 3; generation++) {
                assertThat(runDue()).contains("work-failed", "applied=1");
                String state = tradeDb.queryForObject("""
                        SELECT state FROM trade.work WHERE kind='DUE' AND generation=? AND last_failure IS NOT NULL
                          AND (retry_at IS NULL) = (generation=3)
                        """, String.class, generation);
                assertThat(state).isEqualTo(generation == 3 ? "REVIEW" : "READY");
                tradeDb.update("UPDATE trade.work SET retry_at=now() WHERE kind='DUE' AND state='READY'");
            }
        } finally {
            tradeDb.execute("ALTER TABLE trade.payment_review DROP CONSTRAINT fail_check");
        }
        assertThat(runDue()).contains("work-empty");
        assertThat(tradeDb.queryForObject("SELECT count(*) FROM trade.payment_review", Integer.class)).isZero();
        verifySingleCheckout();
    }

    private static String phase() {
        return tradeDb.queryForObject("SELECT phase FROM trade.purchase WHERE expires_at IS NULL", String.class);
    }

    @Test
    void conflictSecondShopReleasesEarlierLinesWithoutAbandon() throws Exception {
        seed(2);
        try (var relay = new FaultRelay(port, FaultRelay.Fault.INVALID_SECOND)) {
            String result = submit(relay.port(), "partial", BASKET);
            System.out.printf("M4.6 partial phase=%s lines=%s failure=%s balances=%s%n", phase(), states(), lastFailure(),
                    stockDb.queryForList("SELECT available || '/' || reserved FROM inventory ORDER BY shop_id,sku_id", String.class));
            assertThat(result).contains("status=INVALID_ARGUMENT");
        }
        assertThat(phase()).isEqualTo("FAILED");
        assertThat(states()).containsExactly("RELEASED", "RELEASED", "CANCELLED");
        assertThat(lastFailure()).isEqualTo("PERMANENT/INVALID_ARGUMENT");
        assertThat(stockDb.queryForList("SELECT status FROM inventory_reservation ORDER BY shop_id,sku_id", String.class))
                .containsExactly("RELEASED", "RELEASED", "CANCELLED");
        noEventsOrTasks();
        balances("10/0", "5/0", "2/0", "9/0");
    }

    @Test
    void conflictExitAndOverlappingRecoveryReplayAndAbandonReleaseOnlyOnce() throws Exception {
        seed(2);
        interruptAfterCommit(FaultRelay.Fault.INVALID_SECOND_HOLD_RELEASE, Result.RELEASED);
        assertThat(phase()).isEqualTo("FAILING");
        assertThat(states()).containsExactly("RELEASING", "RESERVED", "CONFLICT");
        balances("10/0", "3/2", "2/0", "9/0");
        noEventsOrTasks();
        try (var gate = tradeDb.getDataSource().getConnection(); var statement = gate.createStatement()) {
            gate.setAutoCommit(false);
            statement.execute("SELECT id FROM trade.purchase FOR UPDATE");
            try (var recovering = checkout(port, "recover", 7, "crash", BASKET);
                 var replay = checkout(port, "submit", 7, "crash", BASKET);
                 var abandoning = checkout(port, "abandon", 7, "crash", BASKET)) {
                await().atMost(40, TimeUnit.SECONDS).until(() -> tradeDb.queryForObject("""
                        SELECT count(*) FROM pg_stat_activity WHERE datname='trade' AND wait_event_type='Lock'
                            AND query LIKE 'SELECT phase FROM trade.purchase%'
                        """, Integer.class) == 3);
                gate.commit();
                for (var worker : List.of(recovering, replay, abandoning)) {
                    assertThat(worker.success()).contains("phase=FAILED").doesNotContain("method=Reserve");
                }
            }
        }
        for (String action : List.of("recover", "abandon")) {
            assertThat(resume(port, action, "crash")).contains("phase=FAILED").doesNotContain("trade-rpc");
        }
        assertThat(submit(port, "crash", BASKET)).contains("phase=FAILED").doesNotContain("trade-rpc");
        assertThat(phase()).isEqualTo("FAILED");
        assertThat(states()).containsExactly("RELEASED", "RELEASED", "CANCELLED");
        assertThat(lastFailure()).isEqualTo("PERMANENT/INVALID_ARGUMENT");
        noEventsOrTasks();
        balances("10/0", "5/0", "2/0", "9/0");
    }

    @Test
    void conflictAfterLostSecondReplyCancelsTheCommittedReservation() throws Exception {
        seed(2);
        try (var relay = new FaultRelay(port, FaultRelay.Fault.DROP_SECOND)) {
            assertThat(submit(relay.port(), "lost-b", BASKET)).contains("result=PREPARING");
        }
        assertThat(states()).containsExactly("RESERVED", "RESERVED", "UNKNOWN");
        balances("9/1", "3/2", "1/1", "9/0");
        UUID id = tradeDb.queryForObject("SELECT reservation_id FROM trade.line WHERE state='UNKNOWN'", UUID.class);
        try (var relay = new FaultRelay(port, FaultRelay.Fault.INVALID_SECOND_FIND)) {
            String logs = resume(relay.port(), "recover", "lost-b");
            assertThat(logs).contains("method=Find reservation=" + id, "method=Cancel reservation=" + id,
                    "phase=FAILED").doesNotContain("method=Reserve");
            assertThat(tradeDb.queryForObject("SELECT failure_trace FROM trade.line WHERE shop_id=2", UUID.class))
                    .isEqualTo(callTrace(logs));
        }
        assertThat(states()).containsExactly("RELEASED", "RELEASED", "RELEASED");
        assertThat(stockDb.queryForObject("SELECT count(*) FROM inventory_reservation WHERE status='RELEASED'",
                Integer.class)).isEqualTo(3);
        noEventsOrTasks();
        balances("10/0", "5/0", "2/0", "9/0");
    }

    private static UUID lineId(long shop, long sku) {
        return tradeDb.queryForObject("SELECT reservation_id FROM trade.line WHERE shop_id=? AND sku_id=?",
                UUID.class, shop, sku);
    }

    private static void priorReservation(UUID id, long shop, long sku, int quantity) {
        var channel = NettyChannelBuilder.forAddress("127.0.0.1", port)
                .usePlaintext().build();
        try {
            var request = ReservationRequest.newBuilder()
                    .setReservationId(id.toString()).setShopId(shop).setSkuId(sku).setQuantity(quantity).build();
            assertThat(InventoryReservationsGrpc.newBlockingStub(channel)
                    .withDeadlineAfter(5, TimeUnit.SECONDS).reserve(request).getResult()).isEqualTo(Result.RESERVED);
        } finally {
            channel.shutdownNow();
        }
    }

    @Test
    void conflictLegacyPreparingRecoversWithoutReissuingReserve() throws Exception {
        seed(2);
        try (var child = checkout(port, "prepare", 7, "legacy", BASKET)) {
            child.success();
        }
        priorReservation(lineId(1, 87), 1, 87, 1);
        priorReservation(lineId(1, 88), 1, 88, 2);
        tradeDb.execute("UPDATE trade.line SET state='RESERVED' WHERE shop_id=1");
        tradeDb.execute("UPDATE trade.line SET state='CONFLICT', last_failure='PERMANENT/INVALID_ARGUMENT' WHERE shop_id=2");
        assertThat(resume(port, "recover", "legacy")).contains("phase=FAILED").doesNotContain("method=Reserve");
        assertThat(states()).containsExactly("RELEASED", "RELEASED", "CANCELLED");
        noEventsOrTasks();
        balances("10/0", "5/0", "2/0", "9/0");
    }

    @Test
    void conflictLegacyCancellationSkipsForeignStockAndStillProcessesOtherLines() throws Exception {
        seed(2);
        try (var child = checkout(port, "prepare", 7, "foreign", BASKET)) {
            child.success();
        }
        UUID foreign = lineId(1, 87);
        priorReservation(foreign, 3, 87, 2);
        priorReservation(lineId(1, 88), 1, 88, 2);
        tradeDb.execute("UPDATE trade.purchase SET phase='CANCELLING'");
        tradeDb.execute("UPDATE trade.line SET state='RESERVED' WHERE shop_id=1");
        tradeDb.execute("UPDATE trade.line SET state='CONFLICT', last_failure='PERMANENT/INVALID_ARGUMENT' WHERE shop_id=2");
        balances("10/0", "3/2", "2/0", "7/2");
        String result = resume(port, "recover", "foreign");
        assertThat(result).contains("result=REVIEW").doesNotContain("method=Release reservation=" + foreign,
                "method=Cancel reservation=" + foreign, "method=Reserve");
        assertThat(phase()).isEqualTo("REVIEW");
        assertThat(states()).containsExactly("REVIEW", "RELEASED", "CANCELLED");
        assertThat(tradeDb.queryForObject("""
                SELECT compensation_trace FROM trade.line WHERE reservation_id=? AND compensation_failure='PARAMETER_CONFLICT'
                """, UUID.class, foreign)).isEqualTo(callTrace(result));
        assertThat(resume(port, "abandon", "foreign")).contains("result=REVIEW").doesNotContain("trade-rpc");
        assertThat(stockDb.queryForObject("SELECT status FROM inventory_reservation WHERE reservation_id=?",
                String.class, foreign)).isEqualTo("RESERVED");
        noEventsOrTasks();
        balances("10/0", "5/0", "2/0", "7/2");
    }

    @Test
    void conflictOnReserveNeverCancelsUnrelatedReservation() throws Exception {
        seed(2);
        try (var child = checkout(port, "prepare", 7, "collision", BASKET)) {
            child.success();
        }
        UUID foreign = lineId(2, 87);
        priorReservation(foreign, 3, 87, 1);
        assertThat(submit(port, "legitimate", "1:87:1")).contains("result=AWAITING_PAYMENT");
        UUID other = tradeDb.queryForObject("""
                SELECT reservation_id FROM trade.line JOIN trade.purchase ON purchase_id=id
                 WHERE submit_key='legitimate'
                """, UUID.class);
        balances("9/1", "5/0", "2/0", "8/1");
        assertThat(submit(port, "collision", BASKET)).contains("result=REVIEW")
                .doesNotContain("method=Release reservation=" + foreign, "method=Cancel reservation=" + foreign);
        assertThat(lastFailure()).isEqualTo("PARAMETER_CONFLICT");
        assertThat(tradeDb.queryForList("""
                SELECT state FROM trade.line JOIN trade.purchase ON purchase_id=id
                 WHERE submit_key='collision' ORDER BY shop_id, sku_id
                """, String.class)).containsExactly("RELEASED", "RELEASED", "REVIEW");
        assertThat(resume(port, "recover", "collision")).contains("result=REVIEW").doesNotContain("trade-rpc");
        assertThat(stockDb.queryForList("SELECT reservation_id FROM inventory_reservation WHERE status='RESERVED'",
                UUID.class)).containsExactlyInAnyOrder(foreign, other);
        assertThat(tradeDb.queryForObject("""
                SELECT submit_key FROM trade.purchase JOIN trade.outbox ON id=purchase_id WHERE phase='AWAITING_PAYMENT'
                """, String.class)).isEqualTo("legitimate");
        assertThat(tradeDb.queryForObject("SELECT count(*) FROM trade.work", Integer.class)).isEqualTo(2);
        balances("9/1", "5/0", "2/0", "8/1");
    }

    @Test
    void conflictTransientCompensationIsBoundedWithoutBlockingOtherLines() throws Exception {
        seed(2);
        try (var relay = new FaultRelay(port, FaultRelay.Fault.INVALID_SECOND_UNREACHABLE_FIRST)) {
            submit(relay.port(), "bounded", BASKET);
            assertThat(states()).containsExactly("RELEASING", "RELEASED", "CANCELLED");
            assertThat(phase()).isEqualTo("FAILING");
            assertThat(resume(relay.port(), "recover", "bounded")).contains("result=FAILING");
            assertThat(resume(relay.port(), "recover", "bounded")).contains("result=REVIEW");
        }
        assertThat(tradeDb.queryForObject("""
                SELECT compensation_failures FROM trade.line WHERE state='REVIEW'
                  AND compensation_failure='TRANSIENT/UNAVAILABLE' AND compensation_trace IS NOT NULL
                """, Integer.class)).isEqualTo(3);
        assertThat(resume(port, "recover", "bounded")).contains("result=REVIEW").doesNotContain("trade-rpc");
        noEventsOrTasks();
        balances("9/1", "5/0", "2/0", "9/0");
    }

    private static JdbcTemplate createDatabase(String name) {
        return createDatabase(postgres, name);
    }

    static JdbcTemplate createDatabase(EmbeddedPostgres postgres, String name) {
        var admin = new JdbcTemplate(postgres.getPostgresDatabase());
        String role = name + "_app";
        admin.execute("CREATE ROLE " + role + " LOGIN");
        admin.execute("CREATE DATABASE " + name + " OWNER " + role);
        admin.execute("REVOKE CONNECT ON DATABASE " + name + " FROM PUBLIC");
        return new JdbcTemplate(postgres.getDatabase(role, name));
    }

    @AfterAll
    static void stopServices() throws Exception {
        try (var database = postgres; var server = inventory) {
            // Resource order keeps PostgreSQL alive until the server exits.
        }
    }

    private static Child start(String service, String... arguments) throws IOException {
        return start(postgres, service, arguments);
    }

    static Child start(EmbeddedPostgres postgres, String service, String... arguments) throws IOException {
        return startWithHosts(postgres, service, null, arguments);
    }

    static Child startWithHosts(EmbeddedPostgres postgres, String service, Path hosts, String... arguments)
            throws IOException {
        var command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-jar", System.getProperty(service + ".jar"), "--spring.profiles.active=local",
                "--spring.datasource.url=" + postgres.getJdbcUrl(service + "_app", service),
                "--spring.datasource.username=" + service + "_app",
                "--spring.flyway.url=" + postgres.getJdbcUrl(service + "_app", service),
                "--spring.flyway.user=" + service + "_app"));
        if (hosts != null) command.add(1, "-Djdk.net.hosts.file=" + hosts);
        var coverage = ChildCoverage.configure(command, service);
        command.addAll(List.of(arguments));
        return new Child(new ProcessBuilder(command).redirectErrorStream(true).start(), coverage);
    }

    private static Child trade(int targetPort, String... arguments) throws IOException {
        var options = new ArrayList<>(List.of("--trade.inventory.port=" + targetPort));
        options.addAll(List.of(arguments));
        return start("trade", options.toArray(String[]::new));
    }

    @Test
    void findUsesIndependentJvmsAndDatabases() throws Exception {
        UUID id = UUID.fromString("019b1234-0001-7000-8000-000000000001");
        try (var caller = trade(port, "--trade.action=find", "--trade.reservation=" + id)) {
            String logs = caller.success();
            assertThat(caller.process.pid()).isNotEqualTo(inventory.process.pid());
            var match = Pattern.compile("trade-result trace=([0-9a-f-]+) result=NOT_FOUND").matcher(logs);
            assertThat(match.find()).as(logs).isTrue();
            String trace = match.group(1);
            assertThat(logs).contains("trace=" + trace + " method=Find reservation=" + id + " deadlineMs=5000");
            assertThat(inventory.output.toString()).contains("trace=" + trace + " method=Find deadline=")
                    .doesNotContain("method=Find deadline=null");
            assertThat(tradeDb.queryForObject("SELECT current_user", String.class)).isEqualTo("trade_app");
            assertThat(stockDb.queryForObject("SELECT current_user", String.class)).isEqualTo("inventory_app");
            assertThat(tradeDb.queryForObject("SELECT has_database_privilege('inventory','CONNECT')", Boolean.class))
                    .isFalse();
            assertThat(stockDb.queryForObject("SELECT has_database_privilege('trade','CONNECT')", Boolean.class))
                    .isFalse();
            assertThat(tradeDb.queryForObject("SELECT count(*) FROM flyway_schema_history WHERE success", Long.class))
                    .isPositive();
            System.out.printf("M3.1 inventoryPid=%d tradePid=%d port=%d trace=%s Find=NOT_FOUND deadlineMs=5000%n",
                    inventory.process.pid(), caller.process.pid(), port, trace);
        }
    }

    static final class Child implements AutoCloseable {
        private static final Pattern LISTENING = Pattern.compile(
                "(?:inventory-listener pid=\\d+ address=127\\.0\\.0\\.1|channel-listener|payment-listener|trade-api-listener|trade-worker-listener|payment-worker-listener) port=(\\d+)");
        final Process process;
        final StringBuffer output = new StringBuffer();
        final CompletableFuture<Integer> listening = new CompletableFuture<>();
        final Thread reader;

        final ChildCoverage coverage;

        Child(Process process, ChildCoverage coverage) {
            this.coverage = coverage;
            this.process = process;
            reader = Thread.startVirtualThread(() -> {
                try (var stream = process.inputReader()) {
                    String line;
                    while ((line = stream.readLine()) != null) {
                        output.append(line).append('\n');
                        var match = LISTENING.matcher(line);
                        if (match.find()) {
                            listening.complete(Integer.parseInt(match.group(1)));
                        }
                    }
                    if (!listening.isDone()) {
                        listening.completeExceptionally(new IllegalStateException(output.toString()));
                    }
                } catch (IOException e) {
                    listening.completeExceptionally(e);
                }
            });
        }

        String success() throws InterruptedException {
            assertThat(process.waitFor(45, TimeUnit.SECONDS)).as(output.toString()).isTrue();
            reader.join(5000);
            assertThat(process.exitValue()).as(output.toString()).isZero();
            return output.toString();
        }

        @Override
        public void close() throws InterruptedException {
            if (process.isAlive() && listening.isDone() && !listening.isCompletedExceptionally()) {
                coverage.snapshot(process);
            }
            process.destroy();
            if (!process.waitFor(8, TimeUnit.SECONDS)) {
                process.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
            }
            reader.join(5000);
        }
    }
}
