package com.nexamall.inventory;

import java.util.List;
import java.util.UUID;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;

import static com.nexamall.inventory.InventoryService.Completion;
import static com.nexamall.inventory.Reservation.Status;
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
                        .containsExactlyInAnyOrder("inventory", "inventory_reservation", "inventory_restock", "flyway_schema_history");
                assertThat(first.getBean(InventoryMapper.class).insert(stock)).isOne();
            }
            try (var second = start(postgres)) {
                assertThat(jdbc.queryForList("""
                        SELECT version FROM flyway_schema_history WHERE success ORDER BY installed_rank
                        """, String.class)).containsExactly("1", "2", "3", "4");
                assertThat(second.getBean(InventoryMapper.class).find(1, 87)).isEqualTo(stock);
            }
        }
    }

    @Test
    void restartPreservesAllOutcomesAndReplaysDoNotMoveStock() throws Exception {
        var pending = UUID.fromString("019b1234-0001-7000-8000-000000000011");
        var confirmed = UUID.fromString("019b1234-0001-7000-8000-000000000012");
        var released = UUID.fromString("019b1234-0001-7000-8000-000000000013");
        var rejected = UUID.fromString("019b1234-0001-7000-8000-000000000014");
        var expected = List.of(
                new Reservation(pending, 1, 87, 2, Status.RESERVED),
                new Reservation(confirmed, 1, 87, 3, Status.CONFIRMED),
                new Reservation(released, 1, 87, 4, Status.RELEASED),
                new Reservation(rejected, 1, 87, 3, Status.REJECTED));
        var balance = new Inventory(1, 87, 5, 2);

        try (var postgres = EmbeddedPostgres.start()) {
            try (var first = start(postgres)) {
                var mapper = first.getBean(InventoryMapper.class);
                var service = first.getBean(InventoryService.class);
                mapper.insert(new Inventory(1, 87, 10, 0));
                service.reserve(pending, 1, 87, 2);
                service.reserve(confirmed, 1, 87, 3);
                service.reserve(released, 1, 87, 4);
                // Only one unit remains. Release later makes a fresh request possible.
                assertThat(service.reserve(rejected, 1, 87, 3).status()).isEqualTo(Status.REJECTED);
                assertThat(service.confirm(confirmed)).isEqualTo(Completion.CONFIRMED);
                assertThat(service.release(released)).isEqualTo(Completion.RELEASED);
                assertThat(mapper.find(1, 87)).isEqualTo(balance);
            }

            try (var second = start(postgres)) {
                var mapper = second.getBean(InventoryMapper.class);
                var service = second.getBean(InventoryService.class);
                for (var record : expected) {
                    assertThat(service.find(record.reservationId())).contains(record);
                    assertThat(service.reserve(record.reservationId(), 1, 87, record.quantity())).isEqualTo(record);
                    assertThat(mapper.find(1, 87)).isEqualTo(balance);
                }
                assertThat(service.confirm(confirmed)).isEqualTo(Completion.CONFIRMED);
                assertThat(service.release(released)).isEqualTo(Completion.RELEASED);
                assertThat(service.release(confirmed)).isEqualTo(Completion.STATUS_CONFLICT);
                assertThat(service.confirm(released)).isEqualTo(Completion.STATUS_CONFLICT);
                for (var record : expected) {
                    assertThat(service.find(record.reservationId())).contains(record);
                }
                assertThat(mapper.find(1, 87)).isEqualTo(balance);
            }
        }
    }

    @Test
    void upgradesV1WithoutInventingReservationsAndEnforcesRecordConstraints() throws Exception {
        try (var postgres = EmbeddedPostgres.start()) {
            var source = postgres.getPostgresDatabase();
            var jdbc = new JdbcTemplate(source);
            Flyway.configure().dataSource(source).target("1").load().migrate();
            jdbc.update("INSERT INTO inventory VALUES (1, 87, 8, 2), (3, 87, 5, 0)");
            assertThat(jdbc.queryForObject("SELECT to_regclass('inventory_reservation')", String.class)).isNull();

            try (var app = start(postgres)) {
                var mapper = app.getBean(InventoryMapper.class);
                assertThat(mapper.find(1, 87)).isEqualTo(new Inventory(1, 87, 8, 2));
                assertThat(mapper.find(3, 87)).isEqualTo(new Inventory(3, 87, 5, 0));
                assertThat(jdbc.queryForObject("SELECT count(*) FROM inventory_reservation", Long.class)).isZero();

                var service = app.getBean(InventoryService.class);
                var id = UUID.fromString("019b1234-0001-7000-8000-000000000001");
                assertThat(service.find(id)).isEmpty();
                String insert = "INSERT INTO inventory_reservation VALUES (?, 1, 87, ?, ?)";
                assertThatThrownBy(() -> jdbc.update(insert, id, 0, "RESERVED"))
                        .isInstanceOf(DataIntegrityViolationException.class);
                assertThatThrownBy(() -> jdbc.update(insert, id, 1, "INVALID"))
                        .isInstanceOf(DataIntegrityViolationException.class);
                jdbc.update(insert, id, 9, "REJECTED");
                assertThatThrownBy(() -> jdbc.update(insert, id, 2, "RESERVED"))
                        .isInstanceOf(DuplicateKeyException.class);
                assertThat(service.find(id)).contains(new Reservation(id, 1, 87, 9, Reservation.Status.REJECTED));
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
