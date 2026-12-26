package com.nexamall.merchant;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionSynchronizationUtils;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;

class InvitationMailTest {
    private static final String ADDRESS = "staff@example.invalid";
    private static final String TOKEN = "synthetic-example";
    private final AtomicInteger requests = new AtomicInteger();
    private final AtomicInteger response = new AtomicInteger(204);
    private HttpServer server;
    private InvitationMail mail;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                requests.incrementAndGet();
                String body = new String(exchange.getRequestBody().readNBytes(4097), StandardCharsets.US_ASCII);
                boolean valid = "/deliver".equals(exchange.getRequestURI().toString())
                        && "POST".equals(exchange.getRequestMethod())
                        && ("MERCHANT\nSTAFF\n" + ADDRESS + "\n" + TOKEN).equals(body);
                exchange.getResponseHeaders().set("Location", "/unexpected");
                exchange.sendResponseHeaders(valid ? response.get() : 400, -1);
            }
        });
        server.start();
        mail = new InvitationMail(server.getAddress().getPort());
        TransactionSynchronizationManager.initSynchronization();
    }

    @AfterEach
    void stop() {
        TransactionSynchronizationManager.clearSynchronization();
        server.stop(0);
        mail.close();
    }

    @Test
    void sendsOnceAfterCommit() {
        mail.afterCommit(ADDRESS, TOKEN);
        assertEquals(0, requests.get());
        TransactionSynchronizationUtils.triggerAfterCommit();
        TransactionSynchronizationUtils.triggerAfterCompletion(TransactionSynchronization.STATUS_COMMITTED);
        assertEquals(1, requests.get());
        assertEquals(1, mail.delivered());
        assertEquals(0, mail.failed());
    }

    @Test
    void rollbackDoesNotDeliver() {
        mail.afterCommit(ADDRESS, TOKEN);
        TransactionSynchronizationUtils.triggerAfterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);
        assertEquals(0, requests.get());
        assertEquals(0, mail.failed());
    }

    @ParameterizedTest
    @ValueSource(ints = {307, 503})
    void redirectAndUnavailableMailboxCannotFailCommittedCommand(int status) {
        response.set(status);
        mail.afterCommit(ADDRESS, TOKEN);
        try (var disabled = new InvitationMail(0)) {
            disabled.afterCommit(ADDRESS, TOKEN);
            assertDoesNotThrow(TransactionSynchronizationUtils::triggerAfterCommit);
            assertEquals(1, requests.get());
            assertEquals(1, mail.failed());
            assertEquals(1, disabled.failed());
        }
    }
}
