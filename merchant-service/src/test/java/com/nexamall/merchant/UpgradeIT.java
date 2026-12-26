package com.nexamall.merchant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

import com.nexamall.fixtures.MerchantLab;
import org.junit.jupiter.api.Test;

class UpgradeIT {
    @Test
    void upgradeFromVersionSixPreservesOwnershipAndHistoryWithoutGrantingEmployment() throws Exception {
        try (var lab = new MerchantLab("6")) {
            var db = lab.db();
            var app = lab.runtime();
            assertThat(db.queryForObject("SELECT to_regclass('merchant.employment')::text", String.class)).isNull();
            var merchant = UUID.randomUUID();
            var owner = UUID.randomUUID();
            var shop = UUID.randomUUID();
            app.update("INSERT INTO merchant.business VALUES (?, 'Legacy')", merchant);
            app.update("INSERT INTO merchant.proprietor VALUES (?, 'http://127.0.0.1:9081', 'MERCHANT', ?)",
                    merchant, owner);
            app.update("INSERT INTO merchant.shop(id,business_id,name) VALUES (?, ?, 'A')", shop, merchant);
            app.update("UPDATE merchant.shop SET version=2,intent='PAUSED' WHERE id=?", shop);
            app.update("""
                    INSERT INTO merchant.shop_audit(shop_id,version,actor,domain,action,reason,request_id)
                    VALUES (?,2,?,'MERCHANT','PAUSE','Maintenance',?)
                    """, shop, owner, UUID.randomUUID());
            var queries = List.of("SELECT * FROM merchant.business", "SELECT * FROM merchant.proprietor",
                    "SELECT * FROM merchant.shop", "SELECT * FROM merchant.shop_audit");
            var before = queries.stream().map(query -> app.queryForMap(query)).toList();
            String history = "SELECT * FROM public.flyway_schema_history ORDER BY installed_rank";
            lab.run("migrate", true);
            var upgraded = db.queryForList(history);
            lab.run("migrate", true);
            assertThat(db.queryForList(history)).isEqualTo(upgraded);
            assertThat(db.queryForList("SELECT * FROM merchant.employment")).isEmpty();
            try (var connection = app.getDataSource().getConnection();
                    var statement = connection.createStatement()) {
                for (String sql : List.of("UPDATE merchant.shop_audit SET reason='changed'",
                        "DELETE FROM merchant.shop_audit")) {
                    assertThat(assertThrows(SQLException.class, () -> statement.execute(sql)).getSQLState())
                            .isEqualTo("42501");
                }
            }
            assertThat(queries.stream().map(query -> app.queryForMap(query)).toList()).isEqualTo(before);
        }
    }
}
