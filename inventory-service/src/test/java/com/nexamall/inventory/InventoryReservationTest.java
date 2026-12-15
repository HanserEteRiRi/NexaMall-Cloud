package com.nexamall.inventory;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static com.nexamall.inventory.InventoryApplicationTest.start;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class InventoryReservationTest {

    @Test
    void onlyOneTransactionReservesLastItemAndOtherShopIsUntouched() throws Exception {
        try (var postgres = EmbeddedPostgres.start(); var app = start(postgres)) {
            var mapper = app.getBean(InventoryMapper.class);
            var service = app.getBean(InventoryService.class);
            var transactions = new TransactionTemplate(app.getBean(PlatformTransactionManager.class));
            var jdbc = app.getBean(JdbcTemplate.class);
            var shopC = new Inventory(3, 87, 5, 0);
            mapper.insert(new Inventory(1, 87, 1, 0));
            mapper.insert(shopC);

            int contenders = 8;
            var ready = new CyclicBarrier(contenders);
            var transactionIds = ConcurrentHashMap.<String>newKeySet();
            var results = new ArrayList<Future<Boolean>>();
            int successes = 0;
            try (var pool = Executors.newFixedThreadPool(contenders)) {
                for (int i = 0; i < contenders; i++) {
                    results.add(pool.submit(() -> transactions.execute(status -> {
                        // Hold a real transaction on each connection before releasing the contenders.
                        transactionIds.add(jdbc.queryForObject("SELECT pg_current_xact_id()::text", String.class));
                        await(ready);
                        return service.reserve(1, 87, 1);
                    })));
                }
                for (var result : results) {
                    if (result.get(30, TimeUnit.SECONDS)) {
                        successes++;
                    }
                }
            }
            assertThat(transactionIds).hasSize(contenders);
            assertThat(successes).isOne();
            assertThat(mapper.find(1, 87)).isEqualTo(new Inventory(1, 87, 0, 1));
            assertThat(mapper.find(3, 87)).isEqualTo(shopC);
        }
    }

    private static void await(CyclicBarrier barrier) {
        try {
            barrier.await(15, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        } catch (BrokenBarrierException | TimeoutException e) {
            throw new AssertionError(e);
        }
    }

    @Test
    void rollsBackGenericInsertAndHandwrittenUpdateTogether() throws Exception {
        try (var postgres = EmbeddedPostgres.start(); var app = start(postgres)) {
            var mapper = app.getBean(InventoryMapper.class);
            var service = app.getBean(InventoryService.class);
            var transactions = new TransactionTemplate(app.getBean(PlatformTransactionManager.class));
            var original = new Inventory(1, 87, 4, 1);
            var added = new Inventory(1, 88, 2, 0);
            mapper.insert(original);

            assertThatThrownBy(() -> transactions.executeWithoutResult(status -> {
                assertThat(mapper.insert(added)).isOne();
                assertThat(service.reserve(1, 87, 2)).isTrue();
                assertThat(mapper.find(1, 88)).isEqualTo(added);
                assertThat(mapper.find(1, 87)).isEqualTo(new Inventory(1, 87, 2, 3));
                throw new IllegalStateException("rollback probe");
            })).isInstanceOf(IllegalStateException.class).hasMessage("rollback probe");

            assertThat(mapper.find(1, 88)).isNull();
            assertThat(mapper.find(1, 87)).isEqualTo(original);
        }
    }

    @Test
    void reservesOnlyPositiveQuantitiesWithinAvailableStock() throws Exception {
        try (var postgres = EmbeddedPostgres.start(); var app = start(postgres)) {
            var mapper = app.getBean(InventoryMapper.class);
            var service = app.getBean(InventoryService.class);
            var original = new Inventory(1, 87, 3, 1);
            mapper.insert(original);

            assertThatThrownBy(() -> service.reserve(1, 87, 0)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> service.reserve(1, 87, -1)).isInstanceOf(IllegalArgumentException.class);
            assertThat(service.reserve(1, 88, 1)).isFalse();
            assertThat(service.reserve(1, 87, 4)).isFalse();
            assertThat(mapper.find(1, 87)).isEqualTo(original);
            assertThat(service.reserve(1, 87, 2)).isTrue();
            assertThat(mapper.find(1, 87)).isEqualTo(new Inventory(1, 87, 1, 3));
        }
    }
}
