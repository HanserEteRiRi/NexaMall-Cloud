package com.nexamall.merchant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

import com.nexamall.fixtures.MerchantLab;
import org.junit.jupiter.api.Test;

class MerchantDatabaseIT {
    @Test
    void separateJvmMigratesOnceAndRejectsSwappedRoles() throws Exception {
        try (var lab = new MerchantLab()) {
            var db = lab.db();
            String history = "SELECT * FROM public.flyway_schema_history ORDER BY installed_rank";
            var initial = db.queryForList(history);
            assertThat(initial).isNotEmpty();
            lab.run("migrate", true);
            lab.run("serve", false);
            lab.run("serve", true);
            lab.run("migrate", false);
            assertThat(db.queryForList(history)).isEqualTo(initial);
            assertThat(lab.runtime().queryForList("SELECT code FROM merchant.category", String.class))
                    .containsExactlyInAnyOrder("COMPUTER", "DIGITAL", "FOOD");
            assertThat(lab.runtime().queryForList("SELECT subject FROM merchant.reviewer")).isEmpty();
        }
    }

    @Test
    void runtimeCanAppendMaterialsButCannotProvisionOrChangeSchema() throws Exception {
        try (var lab = new MerchantLab()) {
            var app = lab.runtime();
            var owner = UUID.randomUUID();
            String insert = "INSERT INTO merchant.material(id,owner_id,content) VALUES (?,?,?)";
            for (int size : List.of(1, 4096)) {
                assertThat(app.update(insert, UUID.randomUUID(), owner, new byte[size])).isOne();
            }
            try (var connection = app.getDataSource().getConnection();
                    var statement = connection.createStatement();
                    var material = connection.prepareStatement(insert)) {
                for (int size : List.of(0, 4097)) {
                    material.setObject(1, UUID.randomUUID());
                    material.setObject(2, owner);
                    material.setBytes(3, new byte[size]);
                    assertThat(assertThrows(SQLException.class, material::executeUpdate).getSQLState())
                            .isEqualTo("23514");
                }
                for (String forbidden : List.of(
                        "INSERT INTO merchant.category VALUES ('OTHER')",
                        "UPDATE merchant.material SET content=content",
                        "DELETE FROM merchant.material",
                        "UPDATE merchant.shop SET business_id=business_id",
                        "DELETE FROM merchant.shop",
                        "UPDATE merchant.shop_audit SET reason=reason",
                        "DELETE FROM merchant.shop_audit",
                        "INSERT INTO merchant.reviewer(subject) VALUES (gen_random_uuid())",
                        "UPDATE merchant.reviewer SET subject=subject",
                        "DELETE FROM merchant.reviewer",
                        "TRUNCATE merchant.reviewer",
                        "CREATE TABLE merchant.forbidden(id integer)",
                        "CREATE TABLE public.forbidden(id integer)",
                        "ALTER TABLE merchant.material ADD COLUMN forbidden integer",
                        "SELECT * FROM public.flyway_schema_history")) {
                    var denied = assertThrows(SQLException.class, () -> statement.execute(forbidden), forbidden);
                    assertThat(denied.getSQLState()).as(forbidden).isEqualTo("42501");
                }
            }
            assertThat(app.queryForList("SELECT octet_length(content) FROM merchant.material WHERE owner_id=?",
                    Integer.class, owner)).containsExactlyInAnyOrder(1, 4096);
            for (boolean migration : List.of(true, false)) {
                var other = lab.otherDatabase(migration);
                assertThat(assertThrows(SQLException.class, other::getConnection).getSQLState()).isEqualTo("42501");
                assertThat(assertThrows(SQLException.class, () -> other.getConnection(other.getUsername(), "wrong"))
                        .getSQLState()).isEqualTo("28P01");
            }
        }
    }
}
