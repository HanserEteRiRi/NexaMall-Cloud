package com.nexamall.identity;

import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class Accounts {
    private final IdentityStore store;

    private final Verification verification;

    Accounts(IdentityStore store, Verification verification) {
        this.verification = verification;
        this.store = store;
    }

    @Transactional
    public Verification.Letter register(String domain, Email email, UUID request) {
        if (!"BUYER".equals(domain) && !"MERCHANT".equals(domain)) throw new IllegalArgumentException();
        int created = store.create(domain, email.delivery());
        var account = store.lock(domain, email.key());
        store.audit(request.toString(), domain, account.id(), created == 1 ? "REGISTERED" : "REQUESTED");
        return "PENDING".equals(account.status())
                ? verification.issue(domain, "ACTIVATE", account, request.toString()) : null;
    }
}
