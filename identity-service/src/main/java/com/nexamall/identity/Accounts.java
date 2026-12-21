package com.nexamall.identity;

import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class Accounts {
    private final IdentityStore store;

    Accounts(IdentityStore store) {
        this.store = store;
    }

    @Transactional
    public void register(String domain, Email email, UUID request) {
        if (!"BUYER".equals(domain) && !"MERCHANT".equals(domain)) throw new IllegalArgumentException();
        int created = store.create(domain, email.delivery());
        var account = store.lock(domain, email.key());
        store.audit(request.toString(), domain, account.id(), created == 1 ? "REGISTERED" : "REQUESTED");
    }
}
