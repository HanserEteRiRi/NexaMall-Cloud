package com.nexamall.inventory;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.IntFunction;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.apache.ibatis.executor.Executor;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.plugin.Interceptor;
import org.apache.ibatis.plugin.Intercepts;
import org.apache.ibatis.plugin.Invocation;
import org.apache.ibatis.plugin.Signature;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import static com.nexamall.inventory.InventoryApplicationTest.start;
import static com.nexamall.inventory.InventoryService.Completion;
import static com.nexamall.inventory.Reservation.Status.REJECTED;
import static com.nexamall.inventory.Reservation.Status.RESERVED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class InventoryReservationTest {

    private static EmbeddedPostgres postgres;
    private ConfigurableApplicationContext app;
    private InventoryMapper mapper;
    private InventoryService service;
    private TransactionTemplate transactions;
    private JdbcTemplate jdbc;

    @BeforeAll
    static void createDatabase() throws Exception {
        postgres = EmbeddedPostgres.start();
    }

    @AfterAll
    static void closeDatabase() throws Exception {
        if (postgres != null) {
            postgres.close();
        }
    }

    @BeforeEach
    void openApplication() {
        app = start(postgres);
        mapper = app.getBean(InventoryMapper.class);
        service = app.getBean(InventoryService.class);
        transactions = new TransactionTemplate(app.getBean(PlatformTransactionManager.class));
        jdbc = app.getBean(JdbcTemplate.class);
    }

    @AfterEach
    void resetTemporaryDatabase() {
        if (app != null) {
            app.close();
        }
        new JdbcTemplate(postgres.getPostgresDatabase()).execute("TRUNCATE inventory_restock, inventory_reservation, inventory");
    }

    private static UUID id(int index) {
        return UUID.fromString("019b1234-0001-7000-8000-%012x".formatted(index));
    }

    @Test
    void earlyCancellationSurvivesRestartAndBindsParameters() {
        var initial = new Inventory(1, 87, 5, 0);
        mapper.insert(initial);
        assertThat(service.release(id(1))).isEqualTo(Completion.NOT_FOUND);
        assertThat(service.cancel(id(1), 1, 87, 2)).isEqualTo(Completion.CANCELLED);
        app.close();
        openApplication();
        assertThat(service.cancel(id(1), 1, 87, 2)).isEqualTo(Completion.CANCELLED);
        var cancelled = service.reserve(id(1), 1, 87, 2);
        assertThat(cancelled.status()).isEqualTo(Reservation.Status.CANCELLED);
        assertThat(cancelled.accepted()).isFalse();
        assertThat(service.confirm(id(1))).isEqualTo(Completion.STATUS_CONFLICT);
        assertThat(service.release(id(1))).isEqualTo(Completion.STATUS_CONFLICT);
        assertThatThrownBy(() -> service.reserve(id(1), 1, 87, 1)).isInstanceOf(Reservation.ParameterConflict.class);
        assertThatThrownBy(() -> service.cancel(id(1), 3, 87, 2)).isInstanceOf(Reservation.ParameterConflict.class);
        assertThatThrownBy(() -> service.cancel(id(1), 1, 88, 2)).isInstanceOf(Reservation.ParameterConflict.class);
        assertThat(service.find(id(1))).contains(cancelled);
        assertThat(mapper.find(1, 87)).isEqualTo(initial);
        assertConserved(initial);
    }

    @Test
    void cancellationReleasesOnceAndNeverReversesConfirmation() throws Exception {
        var initial = new Inventory(1, 87, 7, 1);
        mapper.insert(initial);
        service.reserve(id(1), 1, 87, 2);
        service.reserve(id(2), 1, 87, 3);
        service.reserve(id(3), 1, 87, 6);
        service.confirm(id(2));
        assertThatThrownBy(() -> service.cancel(id(1), 1, 87, 3)).isInstanceOf(Reservation.ParameterConflict.class);
        assertThat(service.find(id(1)).orElseThrow().status()).isEqualTo(RESERVED);
        assertThat(race(4, i -> service.cancel(id(1), 1, 87, 2))).containsOnly(Completion.RELEASED);
        assertThat(service.cancel(id(2), 1, 87, 3)).isEqualTo(Completion.STATUS_CONFLICT);
        assertThat(service.cancel(id(3), 1, 87, 6)).isEqualTo(Completion.REJECTED);
        assertThat(service.reserve(id(1), 1, 87, 2).status()).isEqualTo(Reservation.Status.RELEASED);
        assertThat(mapper.find(1, 87)).isEqualTo(new Inventory(1, 87, 4, 1));
        assertConserved(initial);
    }

    @Test
    void concurrentReserveAndCancelLeaveNoOutstandingStock() throws Exception {
        var initial = new Inventory(1, 87, 5, 0);
        mapper.insert(initial);
        var results = race(2, i -> i == 0 ? service.reserve(id(1), 1, 87, 2).status().name()
                : service.cancel(id(1), 1, 87, 2).name());
        assertThat(results).isIn(List.of("RESERVED", "RELEASED"), List.of("CANCELLED", "CANCELLED"));
        assertThat(service.find(id(1)).orElseThrow().status().name()).isEqualTo(results.get(1));
        assertThat(mapper.find(1, 87)).isEqualTo(initial);
        assertConserved(initial);
    }

    @Test
    void failedCancellationCanBeRetriedAfterRollback() {
        var initial = new Inventory(1, 87, 5, 0);
        mapper.insert(initial);
        var pending = service.reserve(id(1), 1, 87, 2);
        failBeforeStockWrite(id(1), Reservation.Status.RELEASED);
        assertThatThrownBy(() -> service.cancel(id(1), 1, 87, 2)).hasRootCauseMessage("stock write probe");
        app.close();
        openApplication();
        assertThat(service.find(id(1))).contains(pending);
        assertThat(mapper.find(1, 87)).isEqualTo(new Inventory(1, 87, 3, 2));
        assertThat(service.cancel(id(1), 1, 87, 2)).isEqualTo(Completion.RELEASED);
        assertThat(mapper.find(1, 87)).isEqualTo(initial);
        assertConserved(initial);
    }

    @Test
    void onlyOneTransactionReservesLastItemAndOtherShopIsUntouched() throws Exception {
        var shopC = new Inventory(3, 87, 5, 0);
        mapper.insert(new Inventory(1, 87, 1, 0));
        mapper.insert(shopC);

        var results = race(8, i -> service.reserve(id(i), 1, 87, 1));
        assertThat(results).filteredOn(Reservation::accepted).hasSize(1);
        assertThat(results).filteredOn(r -> r.status() == REJECTED).hasSize(7);
        for (var result : results) {
            assertThat(service.find(result.reservationId())).contains(result);
        }
        assertThat(mapper.find(1, 87)).isEqualTo(new Inventory(1, 87, 0, 1));
        assertThat(mapper.find(3, 87)).isEqualTo(shopC);
    }

    @Test
    void concurrentRetriesWithEnoughStockReserveOnlyOnce() throws Exception {
        mapper.insert(new Inventory(1, 87, 20, 0));
        var results = race(8, i -> service.reserve(id(1), 1, 87, 2));
        assertThat(results).hasSize(8).containsOnly(new Reservation(id(1), 1, 87, 2, RESERVED));
        assertThat(mapper.find(1, 87)).isEqualTo(new Inventory(1, 87, 18, 2));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM inventory_reservation", Long.class)).isOne();
    }

    private <T> List<T> race(int contenders, IntFunction<T> operation) throws Exception {
        var ready = new CyclicBarrier(contenders);
        var transactionIds = ConcurrentHashMap.<String>newKeySet();
        var futures = new ArrayList<Future<T>>();
        var results = new ArrayList<T>();
        try (var pool = Executors.newFixedThreadPool(contenders)) {
            for (int i = 0; i < contenders; i++) {
                int index = i;
                futures.add(pool.submit(() -> transactions.execute(status -> {
                    transactionIds.add(jdbc.queryForObject("SELECT pg_current_xact_id()::text", String.class));
                    await(ready);
                    return operation.apply(index);
                })));
            }
            for (var result : futures) {
                results.add(result.get(30, TimeUnit.SECONDS));
            }
        }
        assertThat(transactionIds).hasSize(contenders);
        return results;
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
    void retriesAfterLostResponseAndRejectsParameterChanges() {
        mapper.insert(new Inventory(1, 87, 10, 0));
        service.reserve(id(1), 1, 87, 2); // Committed, response discarded.
        assertThat(service.reserve(id(1), 1, 87, 2)).isEqualTo(new Reservation(id(1), 1, 87, 2, RESERVED));
        assertThatThrownBy(() -> service.reserve(id(1), 3, 87, 2)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.reserve(id(1), 1, 88, 2)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.reserve(id(1), 1, 87, 1)).isInstanceOf(IllegalArgumentException.class);
        assertThat(mapper.find(1, 87)).isEqualTo(new Inventory(1, 87, 8, 2));
        assertThat(service.reserve(id(2), 1, 87, 2).accepted()).isTrue();
        assertThat(mapper.find(1, 87)).isEqualTo(new Inventory(1, 87, 6, 4));
    }

    @Test
    void rejectsInvalidInputAndKeepsOriginalRejectionAfterRestocking() {
        var original = new Inventory(1, 87, 3, 1);
        mapper.insert(original);
        assertThatThrownBy(() -> service.reserve(id(1), 1, 87, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.reserve(id(1), 1, 87, -1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.reserve(new UUID(0, 0), 1, 87, 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(service.find(id(1))).isEmpty();
        assertThat(service.reserve(id(1), 1, 88, 1).status()).isEqualTo(REJECTED);
        var rejected = service.reserve(id(2), 1, 87, 4);
        assertThat(rejected.status()).isEqualTo(REJECTED);
        assertThat(mapper.find(1, 87)).isEqualTo(original);
        jdbc.update("UPDATE inventory SET available = 8 WHERE shop_id = 1 AND sku_id = 87");
        assertThat(service.reserve(id(2), 1, 87, 4)).isEqualTo(rejected);
        assertThat(service.reserve(id(3), 1, 87, 4).accepted()).isTrue();
        assertThat(mapper.find(1, 87)).isEqualTo(new Inventory(1, 87, 4, 5));
    }

    @Test
    void rollsBackGenericInsertAndHandwrittenUpdateTogether() {
        var original = new Inventory(1, 87, 4, 1);
        var added = new Inventory(1, 88, 2, 0);
        mapper.insert(original);

        assertThatThrownBy(() -> transactions.executeWithoutResult(status -> {
            assertThat(mapper.insert(added)).isOne();
            assertThat(service.reserve(id(1), 1, 87, 2).accepted()).isTrue();
            assertThat(mapper.find(1, 88)).isEqualTo(added);
            assertThat(mapper.find(1, 87)).isEqualTo(new Inventory(1, 87, 2, 3));
            throw new IllegalStateException("rollback probe");
        })).isInstanceOf(IllegalStateException.class).hasMessage("rollback probe");

        assertThat(mapper.find(1, 88)).isNull();
        assertThat(mapper.find(1, 87)).isEqualTo(original);
        assertThat(service.find(id(1))).isEmpty();
    }

    @Test
    void serviceStartsItsOwnTransactionAndRollsBackClaimOnFailure() {
        var original = new Inventory(1, 87, 4, 1);
        mapper.insert(original);
        failBeforeStockWrite(id(1), RESERVED);
        assertThatThrownBy(() -> service.reserve(id(1), 1, 87, 2)).hasRootCauseMessage("stock write probe");

        transactions.executeWithoutResult(tx -> {
            assertThat(service.find(id(1))).isEmpty();
            assertThat(mapper.find(1, 87)).isEqualTo(original);
        });
    }

    @Test
    void repeatedAndOppositeOperationsRespectTerminalStatesAndConserveEachStockRow() {
        var a = new Inventory(1, 87, 10, 1);
        var c = new Inventory(3, 87, 5, 0);
        var otherSku = new Inventory(1, 88, 7, 0);
        mapper.insert(a);
        mapper.insert(c);
        mapper.insert(otherSku);
        service.reserve(id(1), 1, 87, 3);
        service.reserve(id(2), 3, 87, 2);
        service.reserve(id(3), 1, 88, 1);
        service.reserve(id(4), 1, 87, 2);

        assertThat(service.confirm(id(1))).isEqualTo(Completion.CONFIRMED);
        assertThat(service.confirm(id(1))).isEqualTo(Completion.CONFIRMED);
        assertThat(service.release(id(1))).isEqualTo(Completion.STATUS_CONFLICT);
        assertThat(service.release(id(2))).isEqualTo(Completion.RELEASED);
        assertThat(service.release(id(2))).isEqualTo(Completion.RELEASED);
        assertThat(service.confirm(id(2))).isEqualTo(Completion.STATUS_CONFLICT);
        assertThat(service.confirm(id(3))).isEqualTo(Completion.CONFIRMED);

        var confirmed = service.reserve(id(1), 1, 87, 3);
        var released = service.reserve(id(2), 3, 87, 2);
        assertThat(confirmed.accepted()).isTrue();
        assertThat(confirmed.status()).isEqualTo(Reservation.Status.CONFIRMED);
        assertThat(released.accepted()).isTrue();
        assertThat(released.status()).isEqualTo(Reservation.Status.RELEASED);
        assertThat(mapper.find(1, 87)).isEqualTo(new Inventory(1, 87, 5, 3));
        assertThat(mapper.find(3, 87)).isEqualTo(c);
        assertThat(mapper.find(1, 88)).isEqualTo(new Inventory(1, 88, 6, 0));
        assertConserved(a, c, otherSku);
    }

    @Test
    void unknownAndRejectedReservationsCannotBeCompleted() {
        var initial = new Inventory(1, 87, 1, 0);
        mapper.insert(initial);
        assertThat(service.release(id(1))).isEqualTo(Completion.NOT_FOUND);
        assertThat(service.confirm(id(1))).isEqualTo(Completion.NOT_FOUND);
        assertThat(service.find(id(1))).isEmpty();
        var rejected = service.reserve(id(2), 1, 87, 2);
        assertThat(service.release(id(2))).isEqualTo(Completion.STATUS_CONFLICT);
        assertThat(service.confirm(id(2))).isEqualTo(Completion.STATUS_CONFLICT);
        assertThat(service.find(id(2))).contains(rejected);
        assertThat(mapper.find(1, 87)).isEqualTo(initial);
        assertConserved(initial);
    }

    @Test
    void concurrentConfirmAndReleaseHaveExactlyOneWinner() throws Exception {
        var initial = new Inventory(1, 87, 5, 0);
        mapper.insert(initial);
        service.reserve(id(1), 1, 87, 3);
        var results = race(2, i -> i == 0 ? service.confirm(id(1)) : service.release(id(1)));

        var state = service.find(id(1)).orElseThrow().status();
        if (state == Reservation.Status.CONFIRMED) {
            assertThat(results).containsExactly(Completion.CONFIRMED, Completion.STATUS_CONFLICT);
            assertThat(mapper.find(1, 87)).isEqualTo(new Inventory(1, 87, 2, 0));
        } else {
            assertThat(state).isEqualTo(Reservation.Status.RELEASED);
            assertThat(results).containsExactly(Completion.STATUS_CONFLICT, Completion.RELEASED);
            assertThat(mapper.find(1, 87)).isEqualTo(initial);
        }
        assertConserved(initial);
    }

    @ParameterizedTest
    @EnumSource(value = Reservation.Status.class, names = {"CONFIRMED", "RELEASED"})
    void completionFailureRollsBackStatusAndStock(Reservation.Status target) {
        var initial = new Inventory(1, 87, 5, 0);
        mapper.insert(initial);
        var reserved = service.reserve(id(1), 1, 87, 3);
        failBeforeStockWrite(id(1), target);
        assertThatThrownBy(() -> {
            if (target == Reservation.Status.CONFIRMED) {
                service.confirm(id(1));
            } else {
                service.release(id(1));
            }
        }).hasRootCauseMessage("stock write probe");
        transactions.executeWithoutResult(tx -> {
            assertThat(service.find(id(1))).contains(reserved);
            assertThat(mapper.find(1, 87)).isEqualTo(new Inventory(1, 87, 2, 3));
            assertConserved(initial);
        });
    }

    private void assertConserved(Inventory... initialRows) {
        for (var initial : initialRows) {
            var current = mapper.find(initial.shopId(), initial.skuId());
            long confirmed = jdbc.queryForObject("""
                    SELECT COALESCE(SUM(quantity), 0) FROM inventory_reservation
                     WHERE shop_id = ? AND sku_id = ? AND status = 'CONFIRMED'
                    """, Long.class, initial.shopId(), initial.skuId());
            assertThat(current.available()).isNotNegative();
            assertThat(current.reserved()).isNotNegative();
            assertThat(confirmed + current.available() + current.reserved())
                    .isEqualTo((long) initial.available() + initial.reserved());
        }
    }

    private void failBeforeStockWrite(UUID id, Reservation.Status expected) {
        app.getBean(SqlSessionFactory.class).getConfiguration()
                .addInterceptor(new StockWriteFailure(jdbc, id, expected));
    }

    @Intercepts(@Signature(type = Executor.class, method = "update", args = {MappedStatement.class, Object.class}))
    private record StockWriteFailure(JdbcTemplate jdbc, UUID id, Reservation.Status expected) implements Interceptor {
        @Override
        public Object intercept(Invocation invocation) throws Throwable {
            var statement = (MappedStatement) invocation.getArgs()[0];
            if (statement.getId().startsWith(InventoryMapper.class.getName() + ".")) {
                assertThat(jdbc.queryForObject("SELECT status FROM inventory_reservation WHERE reservation_id = ?",
                        String.class, id)).isEqualTo(expected.name());
                throw new IllegalStateException("stock write probe");
            }
            return invocation.proceed();
        }
    }
}
