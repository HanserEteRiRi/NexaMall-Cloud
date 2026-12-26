package com.nexamall.identity;

import java.util.UUID;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
final class AdminInvite implements ApplicationRunner {
    private static final String PLATFORM = "PLATFORM";
    private final JdbcTemplate db;
    private final TransactionTemplate transactions;
    private final IdentityStore store;
    private final Verification verification;
    private final Sessions sessions;
    private final LocalMail mail;

    AdminInvite(JdbcTemplate db, TransactionTemplate transactions, IdentityStore store,
                Verification verification, Sessions sessions, LocalMail mail) {
        this.db = db;
        this.transactions = transactions;
        this.store = store;
        this.verification = verification;
        this.sessions = sessions;
        this.mail = mail;
    }

    @Override
    public void run(ApplicationArguments args) {
        String address = System.getenv("IDENTITY_BOOTSTRAP_EMAIL");
        if (address == null || address.isBlank()) return;
        var email = Email.parse(address);
        mail.enqueue(transactions.execute(tx -> issue(email, true, UUID.randomUUID().toString())));
    }

    private Verification.Letter issue(Email email, boolean bootstrap, String request) {
        int inserted = db.update(bootstrap ? """
                INSERT INTO identity.account(id,domain,delivery_email,status,super_admin)
                VALUES (gen_random_uuid(),'PLATFORM',?,'AWAITING_BINDING',true) ON CONFLICT DO NOTHING
                """ : """
                INSERT INTO identity.account(id,domain,delivery_email,status)
                VALUES (gen_random_uuid(),'PLATFORM',?,'AWAITING_BINDING') ON CONFLICT DO NOTHING
                """, email.delivery());
        // A repeated deployment can never rotate the first administrator's invitation.
        if (bootstrap && inserted == 0) return null;
        var account = store.lock(PLATFORM, email.key());
        if (inserted == 0 && !Boolean.TRUE.equals(db.queryForObject("""
                SELECT NOT super_admin AND status='AWAITING_BINDING' AND verified_at IS NULL
                FROM identity.account WHERE id=?::uuid
                """, Boolean.class, account.id()))) return null;
        return verification.issue(PLATFORM, "INVITE", account, request);
    }

    private boolean authorized(Sessions.User user) {
        return user != null && "pwd+totp".equals(user.method()) && !db.queryForList("""
                SELECT a.id FROM identity.account a JOIN identity.browser b ON b.account_id=a.id
                WHERE a.id=? AND a.domain='PLATFORM' AND a.super_admin AND a.status='ACTIVE'
                    AND b.id=? AND b.revoked IS NULL AND b.version=a.credential_version
                    AND b.created > clock_timestamp()-interval '5 minutes'
                FOR UPDATE OF a,b
                """, UUID.class, user.account(), user.id()).isEmpty();
    }

    private record Delivery(Verification.Letter letter) {}

    // Presentation hint only. The POST repeats the check in its own transaction.
    @GetMapping("/auth/platform/invite-permission")
    ResponseEntity<String> permission(HttpServletRequest req) {
        boolean allowed = Boolean.TRUE.equals(transactions.execute(tx -> authorized(sessions.current(req, PLATFORM))));
        return allowed ? ResponseEntity.ok("ALLOWED") : ResponseEntity.status(403).body("DENIED");
    }

    @PostMapping("/auth/platform/invite")
    ResponseEntity<String> invite(HttpServletRequest req) {
        try {
            var email = Email.parse(LoginHttp.fields(req, "email").get("email"));
            String request = req.getAttribute("identity.request").toString();
            Delivery delivery = transactions.execute(tx -> {
                var user = sessions.current(req, PLATFORM);
                if (!authorized(user)) return null;
                store.audit(request, PLATFORM, user.account().toString(), "INVITE_AUTHORIZED");
                return new Delivery(issue(email, false, request));
            });
            if (delivery == null) return ResponseEntity.status(403).body("DENIED");
            mail.enqueue(delivery.letter());
            return ResponseEntity.accepted().body("ACCEPTED");
        } catch (IllegalArgumentException invalid) {
            return ResponseEntity.badRequest().body("INVALID_REQUEST");
        }
    }

    @PostMapping("/auth/platform/accept")
    ResponseEntity<String> accept(HttpServletRequest req) {
        try {
            var form = LoginHttp.fields(req, "token", "password");
            String password = form.get("password");
            if (!PasswordPolicy.accepts(password)) return ResponseEntity.badRequest().body("INVALID_PASSWORD");
            String request = req.getAttribute("identity.request").toString();
            boolean accepted = Boolean.TRUE.equals(transactions.execute(tx -> {
                String id = verification.consume(PLATFORM, "INVITE", form.get("token"), request);
                if (id == null) return false;
                int changed = db.update("""
                        UPDATE identity.account SET password_hash=?, verified_at=clock_timestamp(),
                            credential_version=credential_version+1
                        WHERE id=?::uuid AND domain='PLATFORM' AND status='AWAITING_BINDING' AND verified_at IS NULL
                        """, PasswordPolicy.encode(password), id);
                if (changed != 1) throw new IllegalStateException("Invitation state changed");
                store.audit(request, PLATFORM, id, "INVITE_ACCEPTED");
                return true;
            }));
            return accepted ? ResponseEntity.ok("OK") : ResponseEntity.status(401).body("DENIED");
        } catch (IllegalArgumentException invalid) {
            return ResponseEntity.badRequest().body("INVALID_REQUEST");
        }
    }
}
