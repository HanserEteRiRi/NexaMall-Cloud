package com.nexamall.identity;

import static java.nio.charset.StandardCharsets.US_ASCII;

import java.io.IOException;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

@Component
final class LocalMail implements AutoCloseable {
    private final HttpClient client = HttpClient.newBuilder().proxy(ProxySelector.of(null))
            .followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(2)).build();
    private final ThreadPoolExecutor queue = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(32));
    private final int port;
    private final Challenges challenges;
    private final IdentityStore store;
    private final TransactionTemplate transactions;

    LocalMail(@Value("${identity.mail-port:0}") int port, Challenges challenges, IdentityStore store,
              TransactionTemplate transactions) {
        this.port = port;
        this.challenges = challenges;
        this.store = store;
        this.transactions = transactions;
    }

    // The controller calls only after the proxied transaction returns successfully.
    void enqueue(Verification.Letter letter) {
        if (letter == null) return;
        try {
            queue.execute(() -> record(letter, send(letter)));
        } catch (RejectedExecutionException full) {
            record(letter, false);
        }
    }

    // A one-shot process must observe both delivery and its audit before closing the HTTP client.
    void deliverNow(Verification.Letter letter) {
        boolean delivered = send(letter);
        if (!record(letter, delivered) || !delivered) throw new IllegalStateException("Delivery incomplete");
    }

    private boolean send(Verification.Letter letter) {
        if (port <= 0) return false;
        try {
            String payload = String.join("\n", letter.domain(), letter.purpose(), letter.address(),
                    "LOGIN".equals(letter.purpose()) ? letter.token().substring(37) : letter.token());
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/deliver"))
                    .timeout(Duration.ofSeconds(3)).POST(HttpRequest.BodyPublishers.ofString(payload, US_ASCII))
                    .build();
            return client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode() == 204;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        } catch (IOException | RuntimeException unavailable) {
            return false;
        }
    }

    private boolean record(Verification.Letter letter, boolean delivered) {
        try {
            transactions.executeWithoutResult(status -> {
                if (!delivered) {
                    if ("LOGIN".equals(letter.purpose())) challenges.failLogin(letter.token().substring(0,36));
                    else challenges.fail(letter.token().substring(0, 36));
                }
                store.audit(letter.request(), letter.domain(), letter.account(),
                        delivered ? "MAIL_DELIVERED" : "MAIL_FAILED");
            });
            return true;
        } catch (RuntimeException unavailable) {
            LoggerFactory.getLogger(LocalMail.class).warn("delivery audit unavailable request={}", letter.request());
            return false;
        }
    }

    @Override
    public void close() {
        queue.shutdownNow();
        client.close();
    }
}
