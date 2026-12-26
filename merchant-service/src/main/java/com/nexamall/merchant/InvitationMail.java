package com.nexamall.merchant;

import java.io.IOException;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Component
final class InvitationMail implements AutoCloseable {
    private final HttpClient client = HttpClient.newBuilder().proxy(ProxySelector.of(null))
            .followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(2)).build();
    private final int port;
    private final AtomicLong delivered = new AtomicLong();
    private final AtomicLong failed = new AtomicLong();

    InvitationMail(@Value("${merchant.mail.port:0}") int port) {
        this.port = port;
    }

    void afterCommit(String address, String token) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                if (send(address, token)) delivered.incrementAndGet();
                else failed.incrementAndGet();
            }
        });
    }

    // No automatic retries or retained plaintext. A resend issues a replacement credential.
    private boolean send(String address, String token) {
        if (port <= 0 || port > 65535) return false;
        try {
            String payload = String.join("\n", "MERCHANT", "STAFF", address, token);
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/deliver"))
                    .timeout(Duration.ofSeconds(3))
                    .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.US_ASCII)).build();
            return client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode() == 204;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        } catch (IOException | RuntimeException unavailable) {
            return false;
        }
    }

    long delivered() {
        return delivered.get();
    }

    long failed() {
        return failed.get();
    }

    @Override
    public void close() {
        client.close();
    }
}
