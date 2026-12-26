package com.nexamall.identity;

import java.util.*;
import jakarta.servlet.http.*;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

@RestController
class Devices {
    private final Sessions sessions;
    private final AccessTokens tokens;
    private final Clients clients;
    private final IdentityStore store;
    private final JdbcTemplate db;

    Devices(Sessions sessions,AccessTokens tokens,Clients clients,IdentityStore store,JdbcTemplate db) {
        this.sessions=sessions;
        this.tokens=tokens;
        this.clients=clients;
        this.store=store;
        this.db=db;
    }

    static ResponseEntity<String> denied() {
        return ResponseEntity.status(401).body("DENIED");
    }

    @GetMapping("/auth/{area:buyer|merchant|platform}/{action:devices|history}")
    @Transactional
    public ResponseEntity<?> list(@PathVariable String area,@PathVariable String action,HttpServletRequest req) {
        var u=sessions.current(req,area.toUpperCase(Locale.ROOT));
        if (u==null) return denied();
        return ResponseEntity.ok(db.queryForList("""
                SELECT id::text,label,method,created::text,seen::text,id=? AS current_device,
                  revoked IS NOT NULL AS revoked FROM identity.browser
                WHERE account_id=? AND (? OR (revoked IS NULL AND version=?
                  AND seen>clock_timestamp()-interval '30 minutes' AND created>clock_timestamp()-interval '8 hours'))
                ORDER BY created DESC LIMIT 100
                """,u.id(),u.account(),action.equals("history"),u.version()));
    }

    @PostMapping("/auth/{area:buyer|merchant|platform}/{action:logout|revoke|label}")
    @Transactional
    public ResponseEntity<String> change(@PathVariable String area,@PathVariable String action,
                                         HttpServletRequest req,HttpServletResponse res) {
        String domain=area.toUpperCase(Locale.ROOT);
        var u=sessions.current(req,domain);
        if (u==null) return denied();
        boolean logout=action.equals("logout");
        if (action.equals("label")) {
            String label=LoginHttp.fields(req,"label").get("label");
            if (!label.matches("[a-zA-Z0-9 _-]{1,32}") || label.isBlank()) throw new IllegalArgumentException();
            db.update("UPDATE identity.browser SET label=? WHERE id=?",label,u.id());
        } else {
            UUID target=logout ? u.id() : UUID.fromString(LoginHttp.fields(req,"id").get("id"));
            if (!logout && target.equals(u.id()) || db.update("""
                    UPDATE identity.browser SET revoked=clock_timestamp()
                    WHERE id=? AND account_id=? AND revoked IS NULL
                    """,target,u.account())!=1) return ResponseEntity.status(404).body("NOT_FOUND");
            if (logout) res.addHeader("Set-Cookie","NM_"+domain+"=; Path=/; Max-Age=0; HttpOnly; SameSite=Strict");
        }
        store.audit(req.getAttribute("identity.request").toString(),domain,u.account().toString(),
                action.toUpperCase(Locale.ROOT));
        return ResponseEntity.ok("OK");
    }

    @GetMapping("/auth/{area:buyer|merchant|platform}/resource")
    @Transactional
    public ResponseEntity<String> resource(@PathVariable String area, HttpServletRequest req) {
        String header=req.getHeader("Authorization");
        if (header==null || !header.startsWith("Bearer ")) return denied();
        return online(area,header.substring(7)) ? ResponseEntity.ok("OK") : denied();
    }

    @Transactional(timeout=2)
    public boolean matchesRecipient(String raw,String digest) {
        var jwt = tokens.verify(raw,clients.pc("merchant-pc"));
        String key = db.queryForObject("""
                SELECT email_key FROM identity.account WHERE domain='MERCHANT' AND id=?
                  AND status='ACTIVE' AND verified_at IS NOT NULL
                """,String.class,UUID.fromString(Objects.requireNonNull(jwt.getSubject())));
        return HexFormat.of().formatHex(Login.digest(Objects.requireNonNull(key))).equals(digest);
    }

    @Transactional(timeout=2)
    public boolean online(String area,String raw) {
        var pc=clients.pc(area+"-pc");
        try {
            var jwt=tokens.verify(raw,pc);
            String sid=jwt.getClaimAsString("sid");
            if (sid==null) return false;
            var user=sessions.active(UUID.fromString(sid),pc.domain());
            if (user==null || !user.account().toString().equals(jwt.getSubject())
                    || ((Number)jwt.getClaims().get("ver")).longValue()!=user.version()
                    || !Boolean.TRUE.equals(db.queryForObject("""
                         SELECT EXISTS(SELECT FROM identity.grant_code WHERE browser=? AND access_digest=? AND client=?)
                         """,Boolean.class,user.id(),Login.digest(raw),pc.id()))) return false;
            return true;
        } catch (JwtException | IllegalArgumentException rejected) {
            return false;
        }
    }
}
