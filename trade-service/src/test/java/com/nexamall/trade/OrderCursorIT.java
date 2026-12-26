package com.nexamall.trade;

import java.util.UUID;

import com.nexamall.access.AccessPolicy;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import static org.assertj.core.api.Assertions.assertThat;

class OrderCursorIT {
    private static final String ISSUER = AccessPolicy.ISSUER;

    @Test
    void pagesOldAndRecentBuyersUnderGenericPlans() throws Exception {
        try (var pg = EmbeddedPostgres.builder().start()) {
            var ledger = TradeProcessIT.createDatabase(pg, "trade");
            var source = ledger.getDataSource();
            Flyway.configure().dataSource(source).target("15").load().migrate();
            var admin = new JdbcTemplate(pg.getDatabase("postgres", "trade"));
            OrderReaderIT.grant(admin);
            admin.update("""
                    INSERT INTO trade_access.buyer_binding
                    SELECT ?, 'BUYER', lpad(to_hex(n),32,'0')::uuid, n FROM generate_series(1,200) n
                    """, ISSUER);
            ledger.update("""
                    INSERT INTO trade.purchase (id,buyer_id,submit_key,request,currency,total,phase)
                    SELECT lpad(to_hex(n),32,'0')::uuid, (n-1)/200+1, n::text, 'sample', 'JPY', n, 'PREPARING'
                    FROM generate_series(1,40000) n
                    """);
            assertThat(Flyway.configure().dataSource(source).target("16").load().migrate().migrationsExecuted).isEqualTo(1);
            admin.execute("ANALYZE trade_access.buyer_binding");
            admin.execute("ANALYZE trade.purchase");
            try (var db = new SingleConnectionDataSource(pg.getDatabase("trade_reader", "trade").getConnection(), true)) {
                var sql = new JdbcTemplate(db);
                sql.execute("SET plan_cache_mode = force_generic_plan");
                var reader = new OrderReader(db);
                checkBuyer(reader, sql, 1);
                checkBuyer(reader, sql, 200);
                assertThat(reader.page(ISSUER, "BUYER", new UUID(0, 201), null).items()).isEmpty();
                assertThat(reader.page(ISSUER, "BUYER", new UUID(0, 1), new UUID(0, 1)).items()).isEmpty();
                assertThat(reader.page(ISSUER, "MERCHANT", new UUID(0, 1), null).items()).isEmpty();
            }
        }
    }

    private static void checkBuyer(OrderReader reader, JdbcTemplate sql, int buyer) {
        var subject = new UUID(0, buyer);
        UUID before = null;
        for (int page = 0; page < 40; page++) {
            var result = reader.page(ISSUER, "BUYER", subject, before);
            assertThat(result.items()).hasSize(5);
            for (int row = 0; row < 5; row++) {
                int expected = buyer * 200 - page * 5 - row;
                assertThat(result.items().get(row).id()).isEqualTo(new UUID(0, expected));
                assertThat(result.items().get(row).total()).isEqualTo(Integer.toString(expected));
            }
            if (page == 0 || page == 38) explain(sql, buyer, subject, before);
            before = result.next();
            if (page == 39) assertThat(before).isNull();
            else assertThat(before).isEqualTo(result.items().getLast().id());
        }
    }

    // Record a sample, never pin a particular planner decision or wall time.
    private static void explain(JdbcTemplate sql, int buyer, UUID subject, UUID before) {
        String statement = OrderReader.pageSql(before != null);
        for (int i = 1; statement.contains("?"); i++) {
            statement = statement.replaceFirst("[?]", "\\$" + i);
        }
        sql.execute("PREPARE sample AS " + statement);
        String params = "('" + ISSUER + "','BUYER','" + subject + "'," + (before == null ? "" : "'" + before + "',") + "6)";
        var plan = sql.queryForList("EXPLAIN (ANALYZE, BUFFERS, TIMING OFF, SUMMARY OFF) EXECUTE sample" + params, String.class);
        System.out.printf("F2 cursor buyer=%d deep=%s %s%n", buyer, before != null, String.join(" ", plan));
        sql.execute("DEALLOCATE sample");
    }
}
