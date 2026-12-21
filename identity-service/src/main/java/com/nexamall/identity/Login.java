package com.nexamall.identity;

import java.util.*;
import java.security.SecureRandom;
import java.nio.charset.StandardCharsets;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.security.crypto.password.Pbkdf2PasswordEncoder;

@Service
class Login {
    private static final SecureRandom RNG = new SecureRandom();
    private static final Pbkdf2PasswordEncoder CODES = Pbkdf2PasswordEncoder.defaultsForSpringSecurity_v5_8();
    private final String dummy = PasswordPolicy.encode(random());
    private final JdbcTemplate db;
    private final IdentityStore store;

    Login(JdbcTemplate db, IdentityStore store) {
        this.db = db;
        this.store = store;
    }

    static String random() {
        byte[] bytes = new byte[32];
        RNG.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    static byte[] digest(String raw) {
        try {
            return java.security.MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    record User(UUID id, String domain, String address, String hash, long version, boolean active, boolean blocked,boolean factor,boolean pendingAdmin) {
        @Override public String toString() { return "[user]"; }
    }

    User lock(String domain, String key) {
        var users = db.query("""
                SELECT id,delivery_email,password_hash,credential_version,status='ACTIVE',
                       blocked_until>clock_timestamp(),totp IS NOT NULL,status='AWAITING_BINDING' FROM identity.account
                WHERE domain=? AND email_key=? FOR UPDATE
                """, (r,i) -> new User(r.getObject(1,UUID.class),domain,r.getString(2),r.getString(3),
                r.getLong(4),r.getBoolean(5),r.getBoolean(6),r.getBoolean(7),r.getBoolean(8)), domain,key);
        return users.isEmpty() ? null : users.getFirst();
    }

    @Transactional
    public Verification.Letter send(String domain, Email email, UUID flow, UUID request) {
        String code = String.valueOf(RNG.nextInt(90000000)+10000000);
        String encoded = CODES.encode(code);
        User u = lock(domain,email.key());
        if (u == null || !u.active || u.blocked || domain.equals("PLATFORM") || Boolean.TRUE.equals(db.queryForObject(
                "SELECT EXISTS(SELECT FROM identity.login_code WHERE account_id=? AND issued>now()-interval '60 seconds')",
                Boolean.class,u.id))) {
            audit(request,domain,u,"LOGIN_MAIL_SKIPPED");
            return null;
        }
        db.update("UPDATE identity.login_code SET consumed=true WHERE account_id=? AND NOT consumed",u.id);

        db.update("INSERT INTO identity.login_code(id,account_id,version,encoded) VALUES (?,?,?,?)",
                flow,u.id,u.version,encoded);
        audit(request,domain,u,"LOGIN_MAIL");
        return new Verification.Letter(domain,"LOGIN",u.id.toString(),u.address,flow+"."+code,request.toString());
    }

    @Transactional
    public String password(String domain, Email email, String password, UUID request) {
        User u = lock(domain,email.key());
        boolean ok = PasswordPolicy.matches(password, u == null || u.hash == null ? dummy : u.hash);
        return finish(request,domain,u,ok,"pwd");
    }

    @Transactional
    public String code(String domain, UUID flow, String code, UUID request) {
        var keys = db.queryForList("""
                SELECT a.email_key FROM identity.login_code c JOIN identity.account a ON a.id=c.account_id
                WHERE c.id=? AND a.domain=? AND a.domain<>'PLATFORM'
                """,String.class,flow,domain);
        User u = keys.isEmpty() ? null : lock(domain,keys.getFirst());
        if (u == null || !u.active || u.blocked) return finish(request,domain,u,false,"email");
        var encoded = db.queryForList("""
                SELECT encoded FROM identity.login_code WHERE id=? AND version=? AND NOT consumed
                    AND attempts<5 AND issued>clock_timestamp()-interval '180 seconds' FOR UPDATE
                """,String.class,flow,u.version);
        if (encoded.isEmpty()) {
            audit(request,domain,u,"STALE_CODE");
            return null;
        }
        boolean ok = CODES.matches(code,encoded.getFirst());
        int changed = db.update("""
                UPDATE identity.login_code SET consumed=?,attempts=attempts+1
                WHERE id=? AND NOT consumed AND issued>clock_timestamp()-interval '180 seconds'
                """,ok,flow);
        return finish(request,domain,u,ok && changed==1,"email");
    }

    void audit(UUID request,String domain,User u,String event) {
        store.audit(request.toString(),domain,u==null ? null : u.id.toString(),event);
    }

    String finish(UUID request,String domain,User u,boolean ok,String method) {
        if (u == null || !u.active || u.blocked || !ok) {
            boolean limited = u != null && u.blocked;
            if (u != null && (u.active || u.pendingAdmin) && !limited) {
                limited = Boolean.TRUE.equals(db.queryForObject("""
                        UPDATE identity.account SET failures=CASE WHEN blocked_until IS NULL THEN failures+1 ELSE 1 END,
                         blocked_until=CASE WHEN blocked_until IS NULL AND failures>=4
                             THEN clock_timestamp()+interval '120 seconds' END WHERE id=?
                        RETURNING blocked_until IS NOT NULL
                        """,Boolean.class,u.id));
            }
            audit(request,domain,u,limited ? "LOGIN_LIMITED" : "LOGIN_DENIED");
            return null;
        }
        if (u.factor && !method.endsWith("+totp")) {
            String ticket = random();
            db.update("INSERT INTO identity.step_up(secret,account_id,version,method) VALUES (?,?,?,?)",
                    digest(ticket),u.id,u.version,method);
            audit(request,domain,u,"STEP_REQUIRED");
            return "step:"+ticket;
        }
        db.update("UPDATE identity.account SET failures=0,blocked_until=NULL WHERE id=?",u.id);
        String raw = random();
        db.update("INSERT INTO identity.browser(id,secret,account_id,version,method) VALUES (gen_random_uuid(),?,?,?,?)",
                digest(raw),u.id,u.version,method);
        audit(request,domain,u,"LOGIN");
        return raw;
    }
}
