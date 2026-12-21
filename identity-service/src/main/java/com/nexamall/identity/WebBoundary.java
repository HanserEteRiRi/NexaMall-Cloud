package com.nexamall.identity;

import java.io.IOException;
import java.util.UUID;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import org.slf4j.LoggerFactory;
import org.springframework.boot.web.server.servlet.context.ServletWebServerInitializedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
@Order(-200)
final class WebBoundary extends OncePerRequestFilter {
    private final IdentityStore store;

    WebBoundary(IdentityStore store) {
        this.store = store;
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
                || req.getHeader("Origin") != null && !("http://127.0.0.1:" + req.getLocalPort())
                        .equals(req.getHeader("Origin"))) {
            res.setStatus(403);
            return;
        }
        chain.doFilter(req, res);
    }
}
