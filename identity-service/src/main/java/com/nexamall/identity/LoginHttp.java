package com.nexamall.identity;

import java.util.*;
import jakarta.servlet.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.security.web.csrf.CsrfToken;

@RestController
final class LoginHttp {
    private final Login login;
    private final LocalMail mail;

    LoginHttp(Login login, LocalMail mail) {
        this.login = login;
        this.mail = mail;
    }

    @GetMapping("/csrf")
    String csrf(CsrfToken token) {
        return token.getToken();
    }

    @PostMapping("/auth/{area:buyer|merchant|platform}/{action:password|mail|code}")
    String authenticate(@PathVariable String area, @PathVariable String action,
                        HttpServletRequest req, HttpServletResponse res) {
        String domain = area.toUpperCase(Locale.ROOT);
        UUID request = (UUID) req.getAttribute("identity.request");
        if ("PLATFORM".equals(domain) && !"password".equals(action)) {
            res.setStatus(404);
            return "NOT_FOUND";
        }
        String raw = null;
        try {
            if (action.equals("mail")) {
                UUID flow = UUID.randomUUID();
                mail.enqueue(login.send(domain,Email.parse(fields(req,"email").get("email")),flow,request));
                res.setStatus(202);
                return flow.toString();
            }
            if (action.equals("password")) {
                var f = fields(req,"email","password");
                raw = login.password(domain,Email.parse(f.get("email")),f.get("password"),request);
            } else {
                var f = fields(req,"flow","code");
                raw = login.code(domain,UUID.fromString(f.get("flow")),f.get("code"),request);
            }
        } catch (IllegalArgumentException invalid) {
            res.setStatus(401);
            return "DENIED";
        }
        if (raw == null) {
            res.setStatus(401);
            return "DENIED";
        }
        if (raw.startsWith("step:")) {
            res.setStatus(202);
            return raw.substring(5);
        }
        cookie(res,domain,raw);
        return "OK";
    }

    static Map<String,String> fields(HttpServletRequest req, String... expected) {
        if (req.getQueryString()!=null || !"application/x-www-form-urlencoded".equalsIgnoreCase(req.getContentType())
                || !req.getParameterMap().keySet().equals(Set.of(expected))) throw new IllegalArgumentException();
        var result = new HashMap<String,String>();
        for (String key : expected) {
            if (req.getParameterValues(key).length!=1 || req.getParameter(key).length()>512)
                throw new IllegalArgumentException();
            result.put(key,req.getParameter(key));
        }
        return result;
    }

    static void cookie(HttpServletResponse res,String domain,String raw) {
        var cookie = new Cookie("NM_"+domain,raw);
        cookie.setHttpOnly(true);
        cookie.setPath("/");
        cookie.setAttribute("SameSite","Strict");
        res.addCookie(cookie);
    }
}
