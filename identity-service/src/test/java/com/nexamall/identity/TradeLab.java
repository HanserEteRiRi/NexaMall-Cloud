package com.nexamall.identity;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import com.nexamall.access.AccessPolicy;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.springframework.jdbc.core.JdbcTemplate;

final class TradeLab implements AutoCloseable {
    private static final String BASKET = "1:87:1,1:88:2,2:87:1";
    private static final String KEY = "same-key";
    private static final List<String> TABLES = List.of(
            "trade.purchase", "trade.shop_order", "trade.line", "trade_access.buyer_binding",
            "trade.outbox", "trade.work", "trade.payment_review", "trade.inbox", "trade.notice",
            "trade.isolated", "trade.payment_inbox", "trade.refund", "trade.refund_line");
    private final EmbeddedPostgres postgres;
    private final JdbcTemplate admin;
    private final String readerPassword = UUID.randomUUID().toString();
    final UUID first;
    final UUID second;

    TradeLab() throws Exception {
        postgres = EmbeddedPostgres.builder()
                .setServerConfig("listen_addresses", "127.0.0.1")
                .setServerConfig("log_min_messages", "panic")
                .setServerConfig("log_min_error_statement", "panic")
                .setServerConfig("log_error_verbosity", "terse")
                .setDataDirectoryCustomizer(TradeLab::requirePasswords)
                .start();
        try {
            String writerPassword = UUID.randomUUID().toString();
            var bootstrap = new JdbcTemplate(postgres.getPostgresDatabase());
            bootstrap.execute("CREATE ROLE trade_app LOGIN PASSWORD '" + writerPassword + "'");
            bootstrap.execute("CREATE ROLE trade_reader LOGIN PASSWORD '" + readerPassword + "'");
            bootstrap.execute("CREATE DATABASE trade OWNER trade_app");
            for (String database : List.of("trade", "postgres", "template1")) {
                bootstrap.execute("REVOKE ALL ON DATABASE " + database + " FROM PUBLIC");
            }
            admin = new JdbcTemplate(postgres.getDatabase("postgres", "trade"));
            first = prepare(7, writerPassword);
            second = prepare(8, writerPassword);
            admin.execute("ALTER ROLE trade_app NOLOGIN PASSWORD NULL");
            admin.execute("ALTER SCHEMA trade_access OWNER TO CURRENT_USER");
            admin.execute("ALTER TABLE trade_access.buyer_binding OWNER TO CURRENT_USER");
            admin.execute("GRANT CONNECT ON DATABASE trade TO trade_reader");
            admin.execute("GRANT USAGE ON SCHEMA trade_access, trade TO trade_reader");
            admin.execute("GRANT SELECT (issuer,domain,subject,buyer_id) ON trade_access.buyer_binding TO trade_reader");
            admin.execute("GRANT SELECT (id,buyer_id,phase,currency,total) ON trade.purchase TO trade_reader");
            admin.execute("GRANT SELECT (purchase_id,shop_id,total,fulfillment) ON trade.shop_order TO trade_reader");
        } catch (Exception | Error failure) {
            postgres.close();
            throw failure;
        }
    }

    private static void requirePasswords(File directory) {
        var path = directory.toPath().resolve("pg_hba.conf");
        try {
            Files.writeString(path, "host all trade_app,trade_reader 127.0.0.1/32 scram-sha-256\n"
                    + Files.readString(path));
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    private String url() {
        return "jdbc:postgresql://127.0.0.1:" + postgres.getPort() + "/trade";
    }

    private UUID prepare(long buyer, String password) throws IOException, InterruptedException {
        var builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xmx160m", "-XX:ActiveProcessorCount=2", "-jar", System.getProperty("trade.jar"),
                "--spring.profiles.active=local", "--trade.action=prepare", "--trade.inventory.port=9090",
                "--trade.buyer=" + buyer, "--trade.key=" + KEY, "--trade.items=" + BASKET)
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD);
        var env = builder.environment();
        env.keySet().removeIf(key -> key.startsWith("SPRING_") || key.startsWith("TRADE_"));
        env.put("SPRING_DATASOURCE_URL", url());
        env.put("SPRING_DATASOURCE_USERNAME", "trade_app");
        env.put("SPRING_DATASOURCE_PASSWORD", password);
        env.put("SPRING_FLYWAY_URL", url());
        env.put("SPRING_FLYWAY_USER", "trade_app");
        env.put("SPRING_FLYWAY_PASSWORD", password);
        var process = builder.start();
        try {
            if (!process.waitFor(60, TimeUnit.SECONDS)) throw new AssertionError("Trade preparation timed out");
            if (process.exitValue() != 0) throw new AssertionError("Trade preparation exit " + process.exitValue());
        } finally {
            if (process.isAlive()) process.destroyForcibly().waitFor();
        }
        return admin.queryForObject("""
                SELECT id FROM trade.purchase WHERE buyer_id=? AND submit_key=? AND phase='PREPARING'
                  AND currency='JPY' AND total=19500
                """, UUID.class, buyer, KEY);
    }

    void pageExamples() {
        // Synthetic snapshots for pagination and the JavaScript integer boundary.
        for (int i = 1; i <= 5; i++) {
            var id = new UUID(0, i);
            long value = i == 1 ? 9_007_199_254_740_993L : i * 100L;
            admin.update("""
                    INSERT INTO trade.purchase(id,buyer_id,submit_key,request,currency,total,phase)
                    VALUES (?,7,?,'fixture','JPY',?,'PREPARING')
                    """, id, "fixture-" + i, value);
            admin.update("INSERT INTO trade.shop_order(purchase_id,shop_id,total) VALUES (?,?,?)", id, value, value);
            admin.update("""
                    INSERT INTO trade.line(purchase_id,shop_id,sku_id,quantity,unit_price,reservation_id,state)
                    VALUES (?,?,1,1,?,gen_random_uuid(),'NEW')
                    """, id, value, value);
        }
    }

    void bind(UUID subject, long buyer) {
        admin.update("INSERT INTO trade_access.buyer_binding (issuer,domain,subject,buyer_id) VALUES (?,'BUYER',?,?)",
                AccessPolicy.ISSUER, subject, buyer);
    }

    Map<String, String> readerEnv() {
        return Map.of("SPRING_DATASOURCE_URL", url(), "SPRING_DATASOURCE_USERNAME", "trade_reader",
                "SPRING_DATASOURCE_PASSWORD", readerPassword);
    }

    List<String> snapshot() {
        // One statement gives all tables the same snapshot. Include xmin to detect same-value writes,
        // but keep subjects and order contents out of assertion failures.
        String sql = TABLES.stream().map(table -> """
                SELECT '%1$s:' || encode(sha256(convert_to(jsonb_build_array(t.xmin,t)::text,'UTF8')),'hex')
                  FROM %1$s t
                """.formatted(table)).collect(Collectors.joining(" UNION ALL ", "", " ORDER BY 1"));
        return admin.queryForList(sql, String.class);
    }

    @Override
    public void close() throws IOException {
        postgres.close();
    }
}
