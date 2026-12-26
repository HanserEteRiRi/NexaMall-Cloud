package com.nexamall.identity;

import java.io.IOException;
import java.util.Collections;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.regex.Pattern;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.web.server.servlet.context.ServletWebServerInitializedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
@Order(-200)
final class WebBoundary extends OncePerRequestFilter {
    private static final Pattern FORM = Pattern.compile(
            "application/x-www-form-urlencoded(?:;[ \\t]*charset=UTF-8)?", Pattern.CASE_INSENSITIVE);
    private final IdentityStore store;
    private final Function<String, Clients.Pc> lookup;
    private final boolean pages;

    @Autowired
    WebBoundary(IdentityStore store, ObjectProvider<Clients> clients) {
        this(store, id -> clients.getObject().pc(id), System.getenv("NM_ACCOUNT_DIST"));
    }

    WebBoundary(IdentityStore store, Function<String, Clients.Pc> lookup, String dist) {
        this.store = store;
        this.lookup = lookup;
        pages = dist != null && !dist.isBlank();
    }

    private static final Map<String, String> ORIGINS = Map.of(
            "http://127.0.0.1:9101", "buyer-pc",
            "http://127.0.0.1:9102", "merchant-pc",
            "http://127.0.0.1:9103", "platform-pc");

    private boolean publicClient(HttpServletRequest req, String origin) {
        if (!pages || req.getQueryString() != null || req.getHeader("Cookie") != null
                || req.getHeader("Authorization") != null) return false;
        String id = ORIGINS.get(origin);
        if (id == null) return false;
        var pc = lookup.apply(id);
        if (pc == null || !pc.callback().equals(origin + "/callback")) return false;
        if ("/oauth2/jwks".equals(req.getRequestURI())) return "GET".equals(req.getMethod());
        return "/oauth2/token".equals(req.getRequestURI())
                && req.getContentType() != null && FORM.matcher(req.getContentType()).matches()
                && ProtocolBoundary.exchange(req)
                && id.equals(req.getParameter("client_id"))
                && pc.callback().equals(req.getParameter("redirect_uri"));
    }

    @EventListener
    void ready(ServletWebServerInitializedEvent event) {
        if (!store.ready()) throw new IllegalStateException("Invalid runtime database or role");
        LoggerFactory.getLogger(WebBoundary.class).info("identity-ready port={}", event.getWebServer().getPort());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws IOException, ServletException {
        var request = UUID.randomUUID();
        req.setAttribute("identity.request", request);
        res.setHeader("X-Request-Id", request.toString());
        res.setHeader("Cache-Control", "no-store");
        res.setHeader("Referrer-Policy", "no-referrer");
        if (!("127.0.0.1:" + req.getLocalPort()).equals(req.getHeader("Host"))
                || "cross-site".equals(req.getHeader("Sec-Fetch-Site"))
                || Collections.list(req.getHeaders("Origin")).size() > 1) {
            res.setStatus(403);
            return;
        }
        String origin = req.getHeader("Origin");
        if (origin != null && !("http://127.0.0.1:" + req.getLocalPort()).equals(origin)) {
            if (!publicClient(req, origin)) {
                res.setStatus(403);
                return;
            }
            res.addHeader("Vary", "Origin");
            String allowed = ORIGINS.keySet().stream().filter(origin::equals).findFirst().orElseThrow();
            res.setHeader("Access-Control-Allow-Origin", allowed);
        }
        chain.doFilter(req, res);
    }
}
