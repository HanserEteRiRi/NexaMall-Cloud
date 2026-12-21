package com.nexamall.identity;

import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

// All well-formed requests take the same enqueue path before looking up any account.
@Component
final class ResetRequests implements AutoCloseable {
    private final Accounts accounts;
    private final LocalMail mail;
    private final ThreadPoolExecutor requests = new ThreadPoolExecutor(2, 2, 0, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(32));

    ResetRequests(Accounts accounts, LocalMail mail) {
        this.accounts = accounts;
        this.mail = mail;
    }

    void accept(String domain, Email email, UUID request) {
        requests.execute(() -> {
            try {
                mail.enqueue(accounts.forgot(domain, email, request));
            } catch (RuntimeException unavailable) {
                LoggerFactory.getLogger(ResetRequests.class).warn("reset request={} unavailable", request);
            }
        });
    }

    @Override
    public void close() {
        requests.shutdownNow();
    }
}
