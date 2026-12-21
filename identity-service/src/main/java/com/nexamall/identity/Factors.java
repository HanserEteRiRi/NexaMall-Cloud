package com.nexamall.identity;

import java.util.*;
import jakarta.servlet.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

@RestController
class Factors {
    private final Login login;
    private final JdbcTemplate db;
    private final Totp totp;

    Factors(Login login,JdbcTemplate db,Totp totp) {
        this.login=login;
        this.db=db;
        this.totp=totp;
    }

    static String denied(HttpServletResponse res) {
        res.setStatus(401);
        return "DENIED";
    }

    @Transactional
    @PostMapping("/auth/{area:buyer|merchant|platform}/{op:enroll|bind|disable|totp}")
    public String handle(@PathVariable String area,@PathVariable String op,HttpServletRequest req,HttpServletResponse res) {
        UUID request = (UUID)req.getAttribute("identity.request");
        String domain = area.toUpperCase(Locale.ROOT);
        if (op.equals("totp")) {
            var f = LoginHttp.fields(req,"ticket","otp");
            var keys = db.queryForList("""
                    SELECT email_key FROM identity.account JOIN identity.step_up s ON s.account_id=id
                    WHERE secret=? AND domain=?
                    """,String.class,Login.digest(f.get("ticket")),domain);
            if (keys.isEmpty()) return denied(res);
            var u = login.lock(domain,keys.getFirst());
            var methods = db.queryForList("""
                    DELETE FROM identity.step_up WHERE secret=? AND account_id=? AND version=? AND expires>clock_timestamp()
                    RETURNING method
                    """,String.class,Login.digest(f.get("ticket")),u.id(),u.version());
            if (methods.isEmpty()) return denied(res);
            boolean ok = u.active() && !u.blocked() && check(u,f.get("otp"),false)>=0;
            String raw = login.finish(request,domain,u,ok,methods.getFirst()+"+totp");
            if (raw==null) return denied(res);
            LoginHttp.cookie(res,domain,raw);
            return "OK";
        }
        boolean enroll = op.equals("enroll");
        var f = enroll ? LoginHttp.fields(req,"email","password") : LoginHttp.fields(req,"email","password","otp");
        var user=login.lock(domain,Email.parse(f.get("email")).key());
        if (user==null || user.blocked() || !(user.active() || user.pendingAdmin())
                || !PasswordPolicy.matches(f.get("password"),user.hash())) {
            login.finish(request,domain,user,false,"pwd");
            return denied(res);
        }
        if (enroll && !user.factor()) {
            byte[] seed=Totp.seed();
            db.update("UPDATE identity.account SET pending=?,pending_until=clock_timestamp()+interval '5 minutes' WHERE id=?",
                    totp.protect(user.id(),seed),user.id());
            login.audit(request,domain,user,"ENROLL");
            return Base64.getEncoder().encodeToString(seed);
        }
        boolean bind = op.equals("bind");
        if (enroll || bind==user.factor() || !bind && domain.equals("PLATFORM")
                || check(user,f.get("otp"),bind)<0) {
            login.finish(request,domain,user,false,"pwd");
            return denied(res);
        }
        db.update("""
                UPDATE identity.account SET totp=CASE WHEN ? THEN pending END,pending=NULL,pending_until=NULL,
                 credential_version=credential_version+1,status='ACTIVE',failures=0,blocked_until=NULL WHERE id=?
                """,bind,user.id());
        db.update("UPDATE identity.browser SET revoked=clock_timestamp() WHERE account_id=? AND revoked IS NULL",user.id());
        login.audit(request,domain,user,bind?"BOUND":"UNBOUND");
        return "OK";
    }

    private long check(Login.User u,String otp,boolean bind) {
        long step=db.queryForObject("""
                SELECT CASE WHEN ? AND pending_until>clock_timestamp() THEN pending WHEN NOT ? THEN totp END,
                       last_step,clock_timestamp() FROM identity.account WHERE id=?
                """,(r,i)->r.getBytes(1)==null ? -1L : Totp.match(totp.open(u.id(),r.getBytes(1)),otp,
                bind?-1:r.getLong(2),r.getTimestamp(3).toInstant()),bind,bind,u.id());
        if (step>=0) db.update("UPDATE identity.account SET last_step=? WHERE id=?",step,u.id());
        return step;
    }
}
