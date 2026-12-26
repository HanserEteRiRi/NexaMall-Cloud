package com.nexamall.identity;

import java.io.IOException;
import java.util.*;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

final class ProtocolBoundary extends OncePerRequestFilter {
    private final Clients clients;
    private final Sessions sessions;
    private final AccountPages pages;

    ProtocolBoundary(Clients clients,Sessions sessions,AccountPages pages) {
        this.clients=clients;
        this.sessions=sessions;
        this.pages=pages;
    }

    private static boolean exact(HttpServletRequest r,String... names) {
        return r.getParameterMap().keySet().equals(Set.of(names))
                && r.getParameterMap().values().stream().allMatch(v -> v.length==1 && !v[0].isBlank()
                        && v[0].length()<512);
    }

    private static boolean authorize(HttpServletRequest r,Clients.Pc pc) {
        return "GET".equals(r.getMethod()) && exact(r,"client_id","redirect_uri","response_type","scope",
                "state","nonce","code_challenge","code_challenge_method")
                && "code".equals(r.getParameter("response_type"))
                && r.getParameter("state").matches("[a-zA-Z0-9._~-]{24,128}")
                && r.getParameter("nonce").matches("[a-zA-Z0-9._~-]{24,128}")
                && "S256".equals(r.getParameter("code_challenge_method"))
                && r.getParameter("code_challenge").matches("[a-zA-Z0-9_-]{43}")
                && pc.accepts(r.getParameter("scope"));
    }

    private static boolean exchange(HttpServletRequest r) {
        return "POST".equals(r.getMethod()) && r.getQueryString()==null
                && r.getHeader("Authorization")==null
                && exact(r,"grant_type","client_id","redirect_uri","code","code_verifier")
                && "authorization_code".equals(r.getParameter("grant_type"))
                && r.getParameter("code_verifier").matches("[a-zA-Z0-9._~-]{43,128}");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req,HttpServletResponse res,FilterChain chain)
            throws ServletException, IOException {
        String path=req.getRequestURI();
        boolean auth="/oauth2/authorize".equals(path);
        if (auth || "/oauth2/token".equals(path)) {
            var pc=clients.pc(req.getParameter("client_id"));
            if (pc==null || !pc.callback().equals(req.getParameter("redirect_uri"))
                    || !(auth ? authorize(req,pc) : exchange(req))) {
                res.setStatus(400);
                res.setContentType("application/json");
                res.getWriter().write("{\"error\":\"invalid_request\"}");
                return;
            }
            if (auth) {
                var u=sessions.current(req,pc.domain());
                if (u==null) {
                    res.setStatus(401);
                    pages.recovery(req,res);
                    return;
                }
                SecurityContextHolder.getContext().setAuthentication(Grants.principal(u));
            }
        } else if (!Set.of("/.well-known/openid-configuration","/.well-known/oauth-authorization-server",
                "/oauth2/jwks").contains(path)) {
            res.setStatus(404);
            return;
        }
        chain.doFilter(req,res);
    }
}
