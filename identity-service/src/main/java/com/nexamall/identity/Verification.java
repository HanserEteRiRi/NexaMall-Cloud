package com.nexamall.identity;

import static java.nio.charset.StandardCharsets.US_ASCII;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.UUID;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
final class Verification {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Pattern TOKEN = Pattern.compile(
            "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.[A-Za-z0-9_-]{43}");
    private final IdentityStore store;
    private final Challenges challenges;
    private final int lifetime;
    private final int cooldown;

    Verification(IdentityStore store, Challenges challenges, @Value("${identity.lifetime-seconds:900}") int lifetime,
                 @Value("${identity.cooldown-seconds:60}") int cooldown) {
        if (lifetime < 1 || lifetime > 86400 || cooldown < 1 || cooldown > 3600) {
            throw new IllegalArgumentException("Invalid verification policy");
        }
        this.store = store;
        this.challenges = challenges;
        this.lifetime = lifetime;
        this.cooldown = cooldown;
    }

    record Letter(String domain, String purpose, String account, String address, String token, String request) {
        @Override
        public String toString() {
            return "[private delivery]";
        }
    }

    Letter issue(String domain, String purpose, IdentityStore.Account account, String request) {
        if (challenges.limited(account.id(), purpose, cooldown)) {
            store.audit(request, domain, account.id(), "THROTTLED");
            return null;
        }
        challenges.replace(account.id(), purpose);
        String id = UUID.randomUUID().toString();
        byte[] secret = new byte[32];
        RANDOM.nextBytes(secret);
        String token = id + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
        challenges.issue(id, account.id(), domain, purpose, digest(token), lifetime);
        store.audit(request, domain, account.id(), purpose + "_ISSUED");
        return new Letter(domain, purpose, account.id(), account.email(), token, request);
    }

    String consume(String domain, String purpose, String token, String request) {
        String status = "INVITE".equals(purpose) ? "AWAITING_BINDING" : "ACTIVATE".equals(purpose) ? "PENDING" : "ACTIVE";
        String id = TOKEN.matcher(token).matches() ? token.substring(0, 36) : null;
        String account = id == null ? null : challenges.lockOwner(id, domain, purpose, status);
        String result = account == null ? null : challenges.redeem(id, account, domain, purpose, digest(token));
        if ("USED".equals(result)) return account;
        String event = switch (result) {
            case "EXPIRED" -> "EXPIRED";
            case "EXHAUSTED" -> "EXHAUSTED";
            case null, default -> "REJECTED";
        };
        store.audit(request, domain, account, purpose + "_" + event);
        return null;
    }

    private static byte[] digest(String token) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(token.getBytes(US_ASCII));
        } catch (NoSuchAlgorithmException missing) {
            throw new IllegalStateException("Verification digest unavailable", missing);
        }
    }
}
