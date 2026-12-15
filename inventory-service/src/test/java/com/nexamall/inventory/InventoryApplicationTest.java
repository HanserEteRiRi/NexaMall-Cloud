package com.nexamall.inventory;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class InventoryApplicationTest {

    static ConfigurableApplicationContext start(EmbeddedPostgres postgres) {
        String url = postgres.getJdbcUrl("postgres", "postgres");
        return SpringApplication.run(InventoryApplication.class,
                "--server.port=0", "--server.address=127.0.0.1",
                "--spring.datasource.url=" + url,
                "--spring.datasource.username=postgres",
                "--spring.flyway.url=" + url,
                "--spring.flyway.user=postgres");
    }

    @Test
    void migratesEmptyDatabaseOnceAndPreservesStockAcrossRestart() throws Exception {
        try (var postgres = EmbeddedPostgres.start()) {
            var jdbc = new JdbcTemplate(postgres.getPostgresDatabase());
            String tables = "SELECT tablename FROM pg_tables WHERE schemaname = 'public'";
            assertThat(jdbc.queryForList(tables, String.class)).isEmpty();

            var stock = new Inventory(1, 87, 10, 0);
            try (var first = start(postgres)) {
                assertThat(first.getEnvironment().getRequiredProperty("local.server.port", Integer.class))
                        .isPositive();
                assertThat(jdbc.queryForList(tables, String.class))
                        .containsExactlyInAnyOrder("inventory", "flyway_schema_history");
                assertThat(first.getBean(InventoryMapper.class).insert(stock)).isOne();
            }
            try (var second = start(postgres)) {
                assertThat(jdbc.queryForList("SELECT version FROM flyway_schema_history WHERE success",
                        String.class)).containsExactly("1");
                assertThat(second.getBean(InventoryMapper.class).find(1, 87)).isEqualTo(stock);
            }
        }
    }

    @Test
    void isolatesStoresAndEnforcesKeyAndQuantities() throws Exception {
        try (var postgres = EmbeddedPostgres.start(); var app = start(postgres)) {
            var mapper = app.getBean(InventoryMapper.class);
            var shopA = new Inventory(1, 87, 10, 0);
            var shopC = new Inventory(3, 87, 5, 0);
            assertThat(mapper.insert(shopA)).isOne();
            assertThat(mapper.insert(shopC)).isOne();
            assertThat(mapper.find(1, 87)).isEqualTo(shopA);
            assertThat(mapper.find(3, 87)).isEqualTo(shopC);
            assertThat(mapper.find(1, 88)).isNull();
            assertThatThrownBy(() -> mapper.insert(shopA)).isInstanceOf(DuplicateKeyException.class);
            assertThatThrownBy(() -> mapper.insert(new Inventory(1, 88, -1, 0)))
                    .isInstanceOf(DataIntegrityViolationException.class);
            assertThatThrownBy(() -> mapper.insert(new Inventory(1, 88, 0, -1)))
                    .isInstanceOf(DataIntegrityViolationException.class);
        }
    }
}
