package com.nexamall.trade;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

import com.nexamall.trade.TradeProcessIT.Child;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

class RuntimeModeIT {
    @Test
    void packagedApiResolvesTheHeadlessTargetAndReusesItsChannel(@TempDir Path temp) throws Exception {
        int metrics;
        try (var socket = new java.net.ServerSocket(0)) {
            metrics = socket.getLocalPort();
        }
        Path hosts = Files.writeString(temp.resolve("hosts"), "127.0.0.1 localhost inventory-headless inventory collector.observe.svc.cluster.local\n");
        try (var pg = EmbeddedPostgres.start(); var client = HttpClient.newHttpClient()) {
            var seed = TradeProcessIT.createDatabase(pg, "inventory");
            var ledger = TradeProcessIT.createDatabase(pg, "trade");
            try (var inventory = TradeProcessIT.start(pg, "inventory", "--inventory.grpc.mode=local",
                    "--inventory.grpc.port=0")) {
                int target = inventory.listening.get(45, TimeUnit.SECONDS);
                try (var api = TradeProcessIT.startWithHosts(pg, "trade", hosts, "--trade.role=api",
                        "--nm.tracing.enabled=true",
                        "--nm.metrics.enabled=true", "--nm.service=trade", "--nm.role=api", "--nm.metrics.port=" + metrics,
                        "--trade.api.port=0", "--trade.probe=true", "--trade.inventory.mode=headless",
                        "--trade.inventory.port=" + target)) {
                    int port = api.listening.get(45, TimeUnit.SECONDS);
                    for (int i = 0; i < 2; i++) {
                        String result = request(client, port, "/probe", "target=headless", 200);
                        assertThat(result).endsWith("errors=0");
                        String trace = result.split(" ")[0];
                        assertThat(inventory.output.toString().lines()
                                .filter(line -> line.contains(trace + " method=Find"))).hasSize(12);
                    }
                    seed.update("INSERT INTO inventory VALUES (1,87,10,0)");
                    String form = "buyer=7&key=no-collector&items=1:87:1";
                    String order = request(client, port, "/submit", form, 200);
                    assertThat(order).contains("status=AWAITING_PAYMENT");
                    assertThat(request(client, port, "/submit", form, 200)).isEqualTo(order);
                    assertThat(ledger.queryForObject("SELECT origin_context FROM trade.purchase", String.class))
                            .matches("00-[a-f0-9]{32}-[a-f0-9]{16}-01");
                    request(client, port, "/actuator/prometheus", null, 404);
                    for (String path : new String[]{"heapdump", "configprops", "env"}) {
                        request(client, metrics, "/actuator/" + path, null, 404);
                    }
                    assertThat(request(client, metrics, "/actuator/health", null, 200)).isEqualTo("{\"status\":\"UP\"}");
                    assertThat(request(client, metrics, "/actuator/prometheus", null, 200))
                            .contains("jvm_memory", "hikaricp_connections", "process_cpu", "jvm_threads",
                                    "nm_calls_seconds_bucket", "service=\"trade\"", "role=\"api\"")
                            .contains("nm_business_total", "submitted")
                            .doesNotContain("no-collector", "trace=", "buyer=", "/probe", "reservation=");
                }
            }
        }
    }

    @Test
    void headlessResolverAndRoundRobinAreOnTheRuntimeClasspath() {
        assertThat(io.grpc.LoadBalancerRegistry.getDefaultRegistry().getProvider("round_robin")).isNotNull();
        assertThat(io.grpc.NameResolverRegistry.getDefaultRegistry().getProviderForScheme("nm-inventory"))
                .isInstanceOf(InventoryDns.class);
        try (var client = new InventoryClient("headless", 9090)) {
            assertThat(client).isNotNull();
        }
    }

    private static String request(HttpClient client, int port, String path, String data, int status) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(20));
        if (data != null) {
            builder.header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(data));
        }
        var response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        return response.body();
    }

    private static void terminate(Child child, String marker) throws Exception {
        child.coverage.snapshot(child.process);
        assertThat(child.process.toHandle().destroy()).isTrue();
        assertThat(child.process.waitFor(18, TimeUnit.SECONDS)).isTrue();
        child.reader.join(2000);
        // Windows TerminateProcess does not deliver SIGTERM to JVM shutdown hooks.
        if (!System.getProperty("os.name").startsWith("Windows")) {
            assertThat(child.output.toString()).contains(marker);
        }
    }

    @Test
    void separateApiAndWorkerKeepBuyerScopeAndDrainOnTerm() throws Exception {
        try (var pg = EmbeddedPostgres.start(); var client = HttpClient.newHttpClient()) {
            var stock = TradeProcessIT.createDatabase(pg, "inventory");
            var trades = TradeProcessIT.createDatabase(pg, "trade");
            try (var inventory = TradeProcessIT.start(pg, "inventory", "--inventory.grpc.mode=local",
                    "--inventory.grpc.port=0")) {
                int target = inventory.listening.get(45, TimeUnit.SECONDS);
                stock.update("INSERT INTO inventory VALUES (1,87,10,0),(1,88,5,0),(2,87,2,0)");
                try (var api = TradeProcessIT.start(pg, "trade", "--trade.role=api", "--trade.api.port=0",
                        "--trade.inventory.port=" + target, "--trade.expiry-seconds=2")) {
                    int port = api.listening.get(45, TimeUnit.SECONDS);
                    request(client, port, "/ready", null, 200);
                    String key = "buyer=7&key=internal";
                    String basket = key + "&items=1:87:1,1:88:2,2:87:1";
                    String result = request(client, port, "/submit", basket, 200);
                    assertThat(result).contains("status=AWAITING_PAYMENT");
                    assertThat(request(client, port, "/submit", basket, 200)).isEqualTo(result);
                    assertThat(request(client, port, "/query", key, 200)).isEqualTo(result);
                    request(client, port, "/query", "buyer=8&key=internal", 404);
                    request(client, port, "/submit", key + "&items=1:87:2", 409);
                    request(client, port, "/submit", key + "&items=1:87:0", 400);
                    request(client, port, "/query", key + "&buyer=8", 400);
                    assertThat(trades.queryForObject("SELECT count(*) FROM trade.purchase", Integer.class)).isOne();
                    assertThat(stock.queryForObject("SELECT sum(reserved) FROM inventory", Integer.class)).isEqualTo(4);
                    terminate(api, "trade-api-stopped");
                }
                try (var worker = TradeProcessIT.start(pg, "trade", "--trade.role=worker", "--trade.worker.port=0",
                        "--trade.worker.tasks=due,check,resume,refund", "--trade.payment.port=1",
                        "--trade.worker.review-seconds=5", "--trade.worker.interval-ms=150")) {
                    request(client, worker.listening.get(45, TimeUnit.SECONDS), "/health", null, 200);
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(28);
                    while (System.nanoTime() < deadline && trades.queryForObject(
                            "SELECT count(*) FROM trade.payment_review WHERE attempts>=4",
                            Integer.class) == 0) Thread.sleep(200);
                    assertThat(trades.queryForObject("""
                            SELECT attempts>=4 AND last_result='UNKNOWN' AND status='REVIEW'
                            FROM trade.payment_review
                            """, Boolean.class)).isTrue();
                    assertThat(trades.queryForObject("SELECT phase FROM trade.purchase", String.class))
                            .isEqualTo("AWAITING_PAYMENT");
                    assertThat(stock.queryForObject("SELECT sum(reserved) FROM inventory", Integer.class)).isEqualTo(4);
                    assertThat(worker.output.toString()).doesNotContain("retry after");
                    assertThat(worker.output.toString()).doesNotContain("trade-api-listener");
                    terminate(worker, "trade-worker-stopped");
                }
            }
        }
    }

    @Test
    void conflictingRolesFailBeforeOpeningDatabaseOrListener() throws Exception {
        try (var pg = EmbeddedPostgres.start()) {
            for (String name : new String[]{"trade", "payment"}) {
                try (var child = TradeProcessIT.start(pg, name, "--" + name + ".role=worker",
                        "--" + name + ".action=publish")) {
                    assertThat(child.process.waitFor(25, TimeUnit.SECONDS)).isTrue();
                    child.reader.join(2000);
                    assertThat(child.process.exitValue()).isNotZero();
                    assertThat(child.output.toString()).contains(name + ".role").doesNotContain("-listener port=");
                }
            }
        }
    }
}
