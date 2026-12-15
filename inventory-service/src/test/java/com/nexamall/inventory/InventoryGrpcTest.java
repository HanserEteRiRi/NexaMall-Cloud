package com.nexamall.inventory;

import java.net.InetSocketAddress;
import java.util.concurrent.TimeUnit;

import com.nexamall.client.InventoryTestClient;
import com.nexamall.inventory.v1.ReservationKey;
import com.nexamall.inventory.v1.ReservationRequest;
import com.nexamall.inventory.v1.Result;
import io.grpc.Server;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class InventoryGrpcTest {

    private static EmbeddedPostgres postgres;
    private static ConfigurableApplicationContext app;
    private static JdbcTemplate jdbc;
    private Server server;
    private InventoryTestClient client;

    @BeforeAll
    static void startApplication() throws Exception {
        postgres = EmbeddedPostgres.start();
        app = InventoryApplicationTest.start(postgres);
        jdbc = new JdbcTemplate(postgres.getPostgresDatabase());
    }

    @AfterAll
    static void stopApplication() throws Exception {
        try (var database = postgres) {
            if (app != null) {
                app.close();
            }
        }
    }

    @BeforeEach
    void resetStocks() {
        jdbc.execute("TRUNCATE inventory_reservation, inventory");
        jdbc.update("INSERT INTO inventory VALUES (1, 87, 10, 0), (3, 87, 5, 0)");
    }

    private void connect(ServerInterceptor... interceptors) throws Exception {
        var builder = NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1", 0))
                .addService(app.getBean(InventoryGrpcAdapter.class));
        for (var interceptor : interceptors) {
            builder.intercept(interceptor);
        }
        server = builder.build().start();
        assertThat(server.getPort()).isPositive();
        assertThat(server.getListenSockets()).singleElement()
                .isEqualTo(new InetSocketAddress("127.0.0.1", server.getPort()));
        client = new InventoryTestClient(server.getPort());
    }

    @AfterEach
    void disconnect() throws Exception {
        try {
            if (client != null) {
                client.close();
            }
        } finally {
            if (server != null) {
                server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
            }
        }
    }

    private static ReservationRequest request(int index) {
        return ReservationRequest.newBuilder()
                .setReservationId("019b1234-0001-7000-8000-%012x".formatted(index))
                .setShopId(1).setSkuId(87).setQuantity(3).build();
    }

    private static ReservationKey key(ReservationRequest request) {
        return ReservationKey.newBuilder().setReservationId(request.getReservationId()).build();
    }

    private static void assertStock(int shop, int available, int reserved) {
        assertThat(jdbc.queryForObject("""
                SELECT available = ? AND reserved = ? FROM inventory WHERE shop_id = ? AND sku_id = 87
                """, Boolean.class, available, reserved, shop)).isTrue();
    }

    @Test
    void mapsAllOperationsAndIsolatesShopsOverTcp() throws Exception {
        connect();
        var a = request(1);
        var c = request(2).toBuilder().setShopId(3).build();
        assertThat(client.rpc().find(key(a)).getResult()).isEqualTo(Result.NOT_FOUND);
        assertThat(client.rpc().release(key(a)).getResult()).isEqualTo(Result.NOT_FOUND);
        assertThat(client.rpc().reserve(a).getResult()).isEqualTo(Result.RESERVED);
        assertThat(client.rpc().find(key(a)).getDetails()).isEqualTo(a);
        assertThat(client.rpc().reserve(a.toBuilder().setShopId(3).build()).getResult())
                .isEqualTo(Result.PARAMETER_CONFLICT);
        assertThat(client.rpc().cancel(a.toBuilder().setQuantity(1).build()).getResult())
                .isEqualTo(Result.PARAMETER_CONFLICT);
        assertStock(1, 7, 3);
        assertStock(3, 5, 0);
        assertThat(client.rpc().reserve(c).getResult()).isEqualTo(Result.RESERVED);
        assertThat(client.rpc().release(key(c)).getResult()).isEqualTo(Result.RELEASED);
        assertThat(client.rpc().confirm(key(a)).getResult()).isEqualTo(Result.CONFIRMED);
        assertThat(client.rpc().cancel(a).getResult()).isEqualTo(Result.STATUS_CONFLICT);
        assertThat(client.rpc().reserve(request(3).toBuilder().setQuantity(8).build()).getResult())
                .isEqualTo(Result.REJECTED);
        assertThat(client.rpc().cancel(request(4)).getResult()).isEqualTo(Result.CANCELLED);
        assertThat(client.rpc().reserve(request(4)).getResult()).isEqualTo(Result.CANCELLED);
        assertStock(1, 7, 0);
        assertStock(3, 5, 0);
    }

    @Test
    void invalidRequestsReturnInvalidArgumentWithoutWrites() throws Exception {
        connect();
        for (var invalid : new ReservationRequest[] {
                request(1).toBuilder().setReservationId("invalid").build(),
                request(1).toBuilder().setReservationId("019b1234-0001-4000-8000-000000000001").build(),
                request(1).toBuilder().clearQuantity().build(),
                request(1).toBuilder().clearShopId().build(),
                request(1).toBuilder().setSkuId(-1).build()}) {
            var error = assertThrows(StatusRuntimeException.class, () -> client.rpc().reserve(invalid));
            assertThat(error.getStatus().getCode()).isEqualTo(Status.Code.INVALID_ARGUMENT);
        }
        var error = assertThrows(StatusRuntimeException.class, () -> client.rpc().find(ReservationKey.getDefaultInstance()));
        assertThat(error.getStatus().getCode()).isEqualTo(Status.Code.INVALID_ARGUMENT);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM inventory_reservation", Long.class)).isZero();
        assertStock(1, 10, 0);
    }

    @Test
    void rollsBackAndHidesInternalDetailsWhenStockIsInconsistent() throws Exception {
        connect();
        var request = request(1);
        assertThat(client.rpc().reserve(request).getResult()).isEqualTo(Result.RESERVED);
        jdbc.update("UPDATE inventory SET reserved = 0 WHERE shop_id = 1 AND sku_id = 87");
        var error = assertThrows(StatusRuntimeException.class, () -> client.rpc().confirm(key(request)));
        assertThat(error.getStatus().getCode()).isEqualTo(Status.Code.INTERNAL);
        assertThat(error.getStatus().getDescription()).isEqualTo("Inventory operation failed");
        assertThat(client.rpc().find(key(request)).getResult()).isEqualTo(Result.RESERVED);
        assertStock(1, 7, 0);
    }
}
