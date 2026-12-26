package com.nexamall.trade;

import java.util.List;
import java.util.UUID;

import com.nexamall.access.AccessPolicy;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OrderReaderIT {
    private static final String ISSUER = AccessPolicy.ISSUER;
    private static final String BIND = "INSERT INTO trade_access.buyer_binding VALUES (?,?,?,?)";

    static void grant(JdbcTemplate admin) {
        // The existing process fixture runs migrations as trade_app. Retain provisioning
        // rights only in the embedded cluster's admin session after migration.
        admin.execute("ALTER SCHEMA trade_access OWNER TO CURRENT_USER");
        admin.execute("ALTER TABLE trade_access.buyer_binding OWNER TO CURRENT_USER");
        admin.execute("CREATE ROLE trade_reader LOGIN");
        admin.execute("GRANT CONNECT ON DATABASE trade TO trade_reader");
        admin.execute("GRANT USAGE ON SCHEMA trade_access, trade TO trade_reader");
        admin.execute("GRANT SELECT (issuer,domain,subject,buyer_id) ON trade_access.buyer_binding TO trade_reader");
        admin.execute("GRANT SELECT (id,buyer_id,phase,currency,total) ON trade.purchase TO trade_reader");
        admin.execute("GRANT SELECT (purchase_id,shop_id,total,fulfillment) ON trade.shop_order TO trade_reader");
    }

    private static UUID purchase(JdbcTemplate ledger, long buyer) {
        var id = UUID.randomUUID();
        ledger.update("""
                INSERT INTO trade.purchase (id,buyer_id,submit_key,request,currency,total,phase,expires_at)
                VALUES (?,?,'same-key','fixture','JPY',19500,'AWAITING_PAYMENT',now()+interval '5 minutes')
                """, id, buyer);
        ledger.update("INSERT INTO trade.shop_order (purchase_id,shop_id,total) VALUES (?,2,7500),(?,1,12000)", id, id);
        return id;
    }

    @Test
    void pagesOnlyBoundPurchasesAcrossShopsAndKeepsExactTotals() throws Exception {
        try (var pg = EmbeddedPostgres.builder().start()) {
            var ledger = TradeProcessIT.createDatabase(pg, "trade");
            Flyway.configure().dataSource(ledger.getDataSource()).load().migrate();
            var admin = new JdbcTemplate(pg.getDatabase("postgres", "trade"));
            grant(admin);
            var reader = new OrderReader(pg.getDatabase("trade_reader", "trade"));
            var alice = UUID.randomUUID();
            var bob = UUID.randomUUID();
            var empty = new OrderReader.Page(List.of(), null);
            admin.update(BIND, ISSUER, "BUYER", alice, 7);
            admin.update(BIND, ISSUER, "BUYER", bob, 8);
            var expected = new java.util.ArrayList<OrderReader.Summary>();
            for (int i = 10; i > 0; i--) {
                var id = new UUID(0, i);
                long total = i == 10 ? 9007199254740993L : 19500L;
                ledger.update("""
                        INSERT INTO trade.purchase (id,buyer_id,submit_key,request,currency,total,phase)
                        VALUES (?,7,?,'fixture','JPY',?,'PREPARING')
                        """, id, "item-" + i, total);
                ledger.update("INSERT INTO trade.shop_order (purchase_id,shop_id,total) VALUES (?,1,?),(?,2,7500)",
                        id, total - 7500, id);
                expected.add(new OrderReader.Summary(id, "PREPARING", "JPY", Long.toString(total)));
            }
            assertThat(reader.page(ISSUER, "BUYER", bob, null)).isEqualTo(empty);
            var other = purchase(ledger, 8);
            var before = snapshot(admin);
            assertThat(reader.page(ISSUER, "BUYER", UUID.randomUUID(), null)).isEqualTo(empty);
            assertThat(reader.page(ISSUER, "MERCHANT", alice, null)).isEqualTo(empty);
            assertThat(reader.page(ISSUER + "/", "BUYER", alice, null)).isEqualTo(empty);
            var first = reader.page(ISSUER, "BUYER", alice, null);
            assertThat(first).isEqualTo(new OrderReader.Page(expected.subList(0, 5), expected.get(4).id()));
            var last = reader.page(ISSUER, "BUYER", alice, first.next());
            assertThat(last).isEqualTo(new OrderReader.Page(expected.subList(5, 10), null));
            assertThat(reader.page(ISSUER, "BUYER", alice, expected.getLast().id())).isEqualTo(empty);
            assertThat(reader.page(ISSUER, "BUYER", bob, null).items()).extracting(OrderReader.Summary::id)
                    .containsExactly(other);
            assertThat(snapshot(admin)).isEqualTo(before);
        }
    }

    @Test
    void upgradingDoesNotAssignPurchasesAndOnlyExplicitBindingsResolveTheSharedKey() throws Exception {
        try (var pg = EmbeddedPostgres.builder().setServerConfig("log_min_messages","panic").setServerConfig("log_min_error_statement","panic").start()) {
            var ledger = TradeProcessIT.createDatabase(pg, "trade");
            Flyway.configure().dataSource(ledger.getDataSource()).target("14").load().migrate();
            var first = purchase(ledger, 7);
            Flyway.configure().dataSource(ledger.getDataSource()).load().migrate();
            var second = purchase(ledger, 8);
            var admin = new JdbcTemplate(pg.getDatabase("postgres", "trade"));
            grant(admin);
            var reader = new OrderReader(pg.getDatabase("trade_reader", "trade"));
            var alice = UUID.randomUUID();
            var bob = UUID.randomUUID();
            assertThat(reader.read(ISSUER, "BUYER", alice, first)).isNull();
            assertThat(admin.queryForObject("SELECT count(*) FROM trade_access.buyer_binding", Long.class)).isZero();

            admin.update(BIND, ISSUER, "BUYER", alice, 7);
            admin.update(BIND, ISSUER, "BUYER", bob, 8);
            assertThatThrownBy(() -> admin.update(BIND, ISSUER, "BUYER", alice, 9))
                    .isInstanceOf(DuplicateKeyException.class);
            assertThatThrownBy(() -> admin.update(BIND, ISSUER, "BUYER", UUID.randomUUID(), 7))
                    .isInstanceOf(DuplicateKeyException.class);
            assertThatThrownBy(() -> admin.update(BIND, ISSUER, "PLATFORM", UUID.randomUUID(), 9))
                    .isInstanceOf(DataIntegrityViolationException.class);
            assertThatThrownBy(() -> admin.update(BIND, ISSUER + "/", "BUYER", UUID.randomUUID(), 9))
                    .isInstanceOf(DataIntegrityViolationException.class);

            var snapshot = snapshot(admin);
            assertThat(reader.read(ISSUER, "BUYER", alice, first)).isEqualTo(new OrderReader.Order(
                    first, "AWAITING_PAYMENT", "JPY", 19500,
                    List.of(new OrderReader.Shop(1, 12000, "BLOCKED"), new OrderReader.Shop(2, 7500, "BLOCKED"))));
            assertThat(reader.read(ISSUER, "BUYER", bob, second).id()).isEqualTo(second);
            assertThat(reader.read(ISSUER, "BUYER", alice, second)).isNull();
            assertThat(reader.read(ISSUER, "BUYER", bob, first)).isNull();
            assertThat(reader.read(ISSUER, "BUYER", alice, UUID.randomUUID())).isNull();
            assertThat(reader.read(ISSUER, "BUYER", UUID.randomUUID(), first)).isNull();
            assertThat(reader.read(ISSUER, "MERCHANT", alice, first)).isNull();
            assertThat(reader.read(ISSUER, "PLATFORM", alice, first)).isNull();
            assertThat(reader.read(ISSUER + "/", "BUYER", alice, first)).isNull();
            assertThat(snapshot(admin)).isEqualTo(snapshot);
        }
    }

    private static List<String> snapshot(JdbcTemplate admin) {
        return admin.queryForList("""
                SELECT jsonb_build_array(b,p,s,b.xmin,p.xmin,s.xmin)::text
                FROM trade_access.buyer_binding b JOIN trade.purchase p USING (buyer_id)
                JOIN trade.shop_order s ON s.purchase_id = p.id ORDER BY p.id,s.shop_id
                """, String.class);
    }

    @Test
    void readerCannotWriteOrSeePrivateFieldsAndRejectsMisconfiguredCredentials() throws Exception {
        try (var pg = EmbeddedPostgres.builder().setServerConfig("log_min_messages","panic").setServerConfig("log_min_error_statement","panic").start()) {
            var ledger = TradeProcessIT.createDatabase(pg, "trade");
            Flyway.configure().dataSource(ledger.getDataSource()).load().migrate();
            var admin = new JdbcTemplate(pg.getDatabase("postgres", "trade"));
            grant(admin);
            var source = pg.getDatabase("trade_reader", "trade");
            var role = new JdbcTemplate(source);
            denied(ledger, "DELETE FROM trade_access.buyer_binding");
            denied(role, "INSERT INTO trade_access.buyer_binding DEFAULT VALUES");
            denied(role, "DELETE FROM trade_access.buyer_binding");
            denied(role, "UPDATE trade.purchase SET phase='FAILED'");
            denied(role, "UPDATE trade.shop_order SET fulfillment='READY'");
            denied(role, "SELECT request FROM trade.purchase");
            denied(role, "SELECT submit_key FROM trade.purchase");
            denied(role, "SELECT * FROM trade.line");
            assertThatThrownBy(() -> new OrderReader(admin.getDataSource())).isInstanceOf(IllegalStateException.class);
            admin.execute("GRANT UPDATE (buyer_id) ON trade_access.buyer_binding TO trade_reader");
            assertThatThrownBy(() -> new OrderReader(source)).isInstanceOf(IllegalStateException.class);
            admin.execute("REVOKE UPDATE (buyer_id) ON trade_access.buyer_binding FROM trade_reader");
            admin.execute("REVOKE SELECT (total) ON trade.shop_order FROM trade_reader");
            assertThatThrownBy(() -> new OrderReader(source)).hasRootCauseInstanceOf(java.sql.SQLException.class);
        }
    }

    private static void denied(JdbcTemplate db, String sql) {
        assertThatThrownBy(() -> db.execute(sql)).rootCause().isInstanceOfSatisfying(
                java.sql.SQLException.class, ex -> assertThat(ex.getSQLState()).isEqualTo("42501"));
    }
}
