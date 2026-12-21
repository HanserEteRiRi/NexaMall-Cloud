package com.nexamall.identity;

import java.util.UUID;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
class Sessions {
    record User(UUID id,UUID account,String domain,long version,String method,java.time.Instant authenticated) {}
    private final JdbcTemplate db;

    Sessions(JdbcTemplate db) { this.db=db; }

    User current(HttpServletRequest request,String domain) {
        if (request.getCookies()==null) return null;
        for (var c:request.getCookies()) {
            if (c.getName().equals("NM_"+domain)) {
                var list = db.queryForList("SELECT id FROM identity.browser WHERE secret=?",UUID.class,
                        Login.digest(c.getValue()));
                if (!list.isEmpty()) return active(list.getFirst(),domain);
            }
        }
        return null;
    }

    User active(UUID id,String domain) {
        var list=db.query("""
                SELECT b.id,a.id,a.domain,b.version,b.method,b.created FROM identity.browser b JOIN identity.account a
                ON a.id=b.account_id WHERE b.id=? AND a.domain=? AND b.revoked IS NULL
                AND a.status='ACTIVE' AND a.credential_version=b.version
                AND b.seen>clock_timestamp()-interval '30 minutes' AND b.created>clock_timestamp()-interval '8 hours'
                AND (a.totp IS NULL OR b.method LIKE '%+totp') FOR UPDATE OF a,b
                """,(r,i)->new User(r.getObject(1,UUID.class),r.getObject(2,UUID.class),r.getString(3),
                r.getLong(4),r.getString(5),r.getTimestamp(6).toInstant()),id,domain);
        return list.isEmpty()?null:list.getFirst();
    }
}
