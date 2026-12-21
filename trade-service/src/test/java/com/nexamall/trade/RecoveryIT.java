package com.nexamall.trade;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import com.nexamall.trade.TradeProcessIT.Child;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

class RecoveryIT {
    private static int submitWhileUnavailable(EmbeddedPostgres pg) throws Exception {
        // Hold the inventory endpoint open but never acknowledge an RPC.
        try (var silent = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
             var api = TradeProcessIT.start(pg, "trade", "--trade.role=api", "--trade.api.port=0",
                     "--trade.inventory.port=" + silent.getLocalPort());
             var client = HttpClient.newHttpClient()) {
            int port = api.listening.get(45, TimeUnit.SECONDS);
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/submit"))
                    .timeout(Duration.ofSeconds(25))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString("buyer=7&key=resume&items=1:87:1,1:88:2,2:87:1"))
                    .build();
            var reply = client.send(request, HttpResponse.BodyHandlers.ofString());
            assertThat(reply.statusCode()).isEqualTo(200);
            assertThat(reply.body()).contains("status=PREPARING");
            assertThat(api.output.toString()).contains("DEADLINE_EXCEEDED");
            System.out.printf("C.5 inventory timeout at=%s %s%n", Instant.now(), reply.body());
            return silent.getLocalPort();
        }
    }

    private static Child worker(EmbeddedPostgres pg, int target, boolean pause) throws Exception {
        return TradeProcessIT.start(pg, "trade", "--trade.role=worker", "--trade.worker.port=0",
                "--trade.worker.tasks=resume", "--trade.worker.interval-ms=150", "--trade.inventory.port=" + target,
                "--trade.worker.lease-seconds=" + (pause ? 3 : 30),
                "--trade.pause=" + (pause ? "recovery-claimed" : ""));
    }

    private static String owner(Child worker) {
        var match = Pattern.compile("recovery-claim owner=(\\S+)").matcher(worker.output.toString());
        assertThat(match.find()).as(worker.output.toString()).isTrue();
        return match.group(1);
    }

    @Test
    void expiredClaimCannotOverwriteTheWorkerThatResumedTheSameReservations() throws Exception {
        try (var pg = EmbeddedPostgres.start()) {
            var stock = TradeProcessIT.createDatabase(pg, "inventory");
            var trades = TradeProcessIT.createDatabase(pg, "trade");
            int target = submitWhileUnavailable(pg);
            var reservations = trades.queryForList("SELECT reservation_id FROM trade.line", UUID.class);
            assertThat(reservations).hasSize(3).doesNotHaveDuplicates();
            var unknown = trades.queryForObject("SELECT reservation_id FROM trade.line WHERE state='UNKNOWN'", UUID.class);
            assertThat(trades.queryForObject("SELECT count(*) FROM trade.outbox", Integer.class)).isZero();

            try (var inventory = TradeProcessIT.start(pg, "inventory", "--inventory.grpc.mode=local",
                    "--inventory.grpc.port=" + target)) {
                assertThat(inventory.listening.get(45, TimeUnit.SECONDS)).isEqualTo(target);
                stock.update("INSERT INTO inventory VALUES (1,87,10,0),(1,88,5,0),(2,87,2,0),(3,87,9,0)");
                try (var first = worker(pg, target, true)) {
                    first.listening.get(45, TimeUnit.SECONDS);
                    await().atMost(15, TimeUnit.SECONDS).until(() ->
                            first.output.indexOf("local-checkpoint=recovery-claimed") >= 0);
                    var leaseEnd = trades.queryForObject("""
                            SELECT recovery_until FROM trade.purchase WHERE phase='PREPARING'
                               AND recovery_generation=1 AND recovery_owner=?
                            """, java.sql.Timestamp.class, owner(first)).toInstant();
                    System.out.printf("C.5 paused at=%s pid=%d owner=%s leaseEnd=%s%n",
                            Instant.now(), first.process.pid(), owner(first), leaseEnd);
                    try (var next = worker(pg, target, false)) {
                        next.listening.get(45, TimeUnit.SECONDS);
                        await().atMost(35, TimeUnit.SECONDS).untilAsserted(() ->
                                assertThat(next.output.toString()).containsPattern("recovery-finish .*applied=1"));
                        assertThat(next.process.pid()).isNotEqualTo(first.process.pid());
                        assertThat(owner(next)).isNotEqualTo(owner(first));
                        assertThat(next.output.toString()).contains("method=Find reservation=" + unknown,
                                "method=Reserve reservation=" + unknown);
                        var claim = Pattern.compile("claimed_ms=(\\d+)").matcher(next.output.toString());
                        assertThat(claim.find()).isTrue();
                        long claimed = Long.parseLong(claim.group(1));
                        assertThat(claimed).isGreaterThanOrEqualTo(leaseEnd.toEpochMilli());
                        System.out.printf("C.5 takeover at=%s waitMs=%d pid=%d owner=%s%n",
                                Instant.ofEpochMilli(claimed), claimed - leaseEnd.toEpochMilli() + 3000,
                                next.process.pid(), owner(next));

                        first.process.getOutputStream().write('\n');
                        first.process.getOutputStream().flush();
                        await().atMost(15, TimeUnit.SECONDS).untilAsserted(() ->
                                assertThat(first.output.toString()).containsPattern("recovery-finish .*applied=0"));
                        assertThat(first.output.toString()).doesNotContain("trade-rpc");
                        assertThat(trades.queryForObject("""
                                SELECT phase='AWAITING_PAYMENT' AND total=19500 AND recovery_generation=2
                                   AND recovery_owner IS NULL AND recovery_until IS NULL AND recovery_failures=0
                                  FROM trade.purchase
                                """, Boolean.class)).isTrue();
                        assertThat(trades.queryForList("SELECT reservation_id FROM trade.line WHERE state='RESERVED'",
                                UUID.class)).containsExactlyInAnyOrderElementsOf(reservations);
                        assertThat(stock.queryForList("""
                                SELECT reservation_id FROM inventory_reservation WHERE status='RESERVED'
                                """, UUID.class)).containsExactlyInAnyOrderElementsOf(reservations);
                        assertThat(stock.queryForList("""
                                SELECT available || '/' || reserved FROM inventory ORDER BY shop_id,sku_id
                                """, String.class)).containsExactly("9/1", "3/2", "1/1", "9/0");
                        assertThat(trades.queryForObject("SELECT count(*) FROM trade.outbox", Integer.class)).isOne();
                        assertThat(trades.queryForList("SELECT kind FROM trade.work", String.class))
                                .containsExactlyInAnyOrder("PUBLISH", "DUE");
                        System.out.printf("C.5 verified at=%s staleApplied=0 generation=2%n", Instant.now());
                    }
                }
            }
        }
    }
}
