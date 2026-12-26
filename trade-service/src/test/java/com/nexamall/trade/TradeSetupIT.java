package com.nexamall.trade;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.nexamall.access.AccessPolicy;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TradeSetupIT {
    private static JdbcTemplate database(EmbeddedPostgres pg) {
        var db = new JdbcTemplate(pg.getPostgresDatabase());
        db.execute("CREATE ROLE trade_migrate LOGIN");
        db.execute("CREATE ROLE trade_reader LOGIN");
        db.execute("CREATE ROLE trade_seed LOGIN");
        db.execute("CREATE DATABASE trade OWNER trade_migrate");
        db.execute("REVOKE ALL ON DATABASE trade FROM PUBLIC");
        db.execute("GRANT CONNECT ON DATABASE trade TO trade_reader,trade_seed");
        return new JdbcTemplate(pg.getDatabase("postgres", "trade"));
    }

    private static Map<String, String> job(EmbeddedPostgres pg, UUID buyer) {
        var env = new HashMap<String, String>();
        env.put("SPRING_DATASOURCE_URL", "jdbc:postgresql://127.0.0.1:" + pg.getPort() + "/trade");
        env.put("SPRING_DATASOURCE_PASSWORD", UUID.randomUUID().toString());
        env.put("SPRING_DATASOURCE_USERNAME", buyer == null ? "trade_migrate" : "trade_seed");
        env.put("TRADE_ROLE", buyer == null ? "migrate" : "prepare");
        if (buyer != null) env.put("PC_BUYER_ID", buyer.toString());
        return env;
    }

    @Test
    void migrateUpgradeAndReplay() throws Exception {
        try (var pg = EmbeddedPostgres.builder().start()) {
            var db = database(pg);
            var buyer = UUID.randomUUID();
            var migrate = job(pg, null);
            migrate.put("PC_PREVIOUS", "true");
            TradeSetup.run(migrate);
            String versions = "SELECT count(*) FROM flyway_schema_history WHERE success AND version IS NOT NULL";
            assertThat(db.queryForObject(versions, Integer.class)).isEqualTo(15);
            TradeSetup.run(job(pg, buyer));
            var id = db.queryForObject("SELECT id FROM trade.purchase", UUID.class);
            TradeSetup.run(job(pg, null));
            TradeSetup.run(job(pg, null));
            TradeSetup.run(job(pg, buyer));
            assertThat(db.queryForObject(versions, Integer.class)).isEqualTo(16);
            var reader = new OrderReader(pg.getDatabase("trade_reader", "trade"));
            assertThat(reader.read(AccessPolicy.ISSUER, "BUYER", buyer, id))
                    .isEqualTo(new OrderReader.Order(id, "PREPARING", "JPY", 19500, List.of(
                            new OrderReader.Shop(1, 12000, "BLOCKED"), new OrderReader.Shop(2, 7500, "BLOCKED"))));
            assertThat(db.queryForObject("""
                    SELECT count(*)=3 AND sum(quantity)=4 AND sum(subtotal)=19500 FROM trade.line
                    """, Boolean.class)).isTrue();
            assertThat(db.queryForObject("""
                    SELECT NOT has_any_column_privilege('trade_reader','trade.line','SELECT')
                       AND NOT has_any_column_privilege('trade_seed','trade.purchase','UPDATE')
                       AND NOT has_any_column_privilege('trade_seed','trade.outbox','SELECT,INSERT')
                       AND NOT has_table_privilege('trade_seed','trade_access.buyer_binding','DELETE')
                    """, Boolean.class)).isTrue();
            assertThatThrownBy(() -> new OrderReader(pg.getDatabase("trade_seed", "trade")))
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void rejectConflictsAndMixedModes() throws Exception {
        try (var pg = EmbeddedPostgres.builder().start()) {
            var db = database(pg);
            var buyer = UUID.randomUUID();
            var prepare = job(pg, buyer);
            assertThatThrownBy(() -> TradeSetup.run(prepare, "--trade.action=prepare"))
                    .isInstanceOf(IllegalArgumentException.class);
            for (var key : List.of("TRADE_ACTION", "SPRING_PROFILES_ACTIVE", "NM_PC_NETWORK",
                    "SPRING_DATASOURCE_USERNAME", "PC_PREVIOUS")) {
                var mixed = job(pg, buyer);
                mixed.put(key, "trade_reader");
                assertThatThrownBy(() -> TradeSetup.run(mixed)).isInstanceOf(IllegalArgumentException.class);
            }
            TradeSetup.run(job(pg, null));
            TradeSetup.run(prepare);
            assertThatThrownBy(() -> TradeSetup.run(job(pg, UUID.randomUUID())))
                    .isInstanceOf(IllegalStateException.class);
            db.update("UPDATE trade.line SET quantity=2 WHERE shop_id=2");
            assertThatThrownBy(() -> TradeSetup.run(prepare)).isInstanceOf(IllegalStateException.class);
            db.update("UPDATE trade.line SET quantity=1 WHERE shop_id=2");
            db.update("DELETE FROM trade_access.buyer_binding");
            assertThatThrownBy(() -> TradeSetup.run(prepare)).isInstanceOf(IllegalStateException.class);
            assertThat(db.queryForObject("SELECT count(*) FROM trade_access.buyer_binding", Integer.class)).isZero();
            assertThat(db.queryForObject("SELECT count(*) FROM trade.purchase", Integer.class)).isOne();
        }
    }
}
