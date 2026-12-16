package com.nexamall.trade;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;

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
    }

    private static JdbcTemplate createDatabase(String name) {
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
        var command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-jar", System.getProperty(service + ".jar"), "--spring.profiles.active=local",
                "--spring.datasource.url=" + postgres.getJdbcUrl(service + "_app", service),
                "--spring.datasource.username=" + service + "_app",
                "--spring.flyway.url=" + postgres.getJdbcUrl(service + "_app", service),
                "--spring.flyway.user=" + service + "_app"));
        command.addAll(List.of(arguments));
        return new Child(new ProcessBuilder(command).redirectErrorStream(true).start());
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

    private static final class Child implements AutoCloseable {
        private static final Pattern LISTENING = Pattern.compile("inventory-listener pid=\\d+ address=127\\.0\\.0\\.1 port=(\\d+)");
        final Process process;
        final StringBuffer output = new StringBuffer();
        final CompletableFuture<Integer> listening = new CompletableFuture<>();
        final Thread reader;

        Child(Process process) {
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
            process.destroy();
            if (!process.waitFor(8, TimeUnit.SECONDS)) {
                process.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
            }
            reader.join(5000);
        }
    }
}
