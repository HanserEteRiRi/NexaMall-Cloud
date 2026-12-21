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

    @Transactional
    public Verification.Letter forgot(String domain, Email email, UUID request) {
        var account = store.lock(domain, email.key());
        store.audit(request.toString(), domain, account == null ? null : account.id(), "RESET_REQUESTED");
        if (account == null || !"ACTIVE".equals(account.status())) return null;
        return verification.issue(domain, "RESET", account, request.toString());
    }

    @Transactional
    public boolean change(String domain, boolean activate, String token, String password, UUID request) {
        String account = verification.consume(domain, activate ? "ACTIVATE" : "RESET", token, request.toString());
        if (account == null) return false;
        String encoded = PasswordPolicy.encode(password);
        if (store.change(account, domain, activate ? "PENDING" : "ACTIVE", encoded) != 1) {
            throw new IllegalStateException("Account state changed");
        }
        store.audit(request.toString(), domain, account, activate ? "ACTIVATED" : "RESET");
        return true;
    }
}
