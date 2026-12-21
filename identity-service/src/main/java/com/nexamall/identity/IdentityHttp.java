package com.nexamall.identity;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.IOException;
import java.net.URLDecoder;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
final class IdentityHttp {
    private static final Logger LOG = LoggerFactory.getLogger(IdentityHttp.class);
    private final IdentityStore store;
    private final Accounts accounts;
    private final LocalMail mail;
    private final ResetRequests resets;

    IdentityHttp(IdentityStore store, Accounts accounts, LocalMail mail, ResetRequests resets) {
        this.mail = mail;
        this.resets = resets;
        this.store = store;
        this.accounts = accounts;
    }

    @RequestMapping({
            "/health",
            "/buyer/register", "/buyer/activate", "/buyer/forgot", "/buyer/reset",
            "/merchant/register", "/merchant/activate", "/merchant/forgot", "/merchant/reset",
            "/auth/platform/forgot", "/auth/platform/reset"
    })
    void handle(HttpServletRequest exchange, HttpServletResponse response) throws IOException {
        var request = (UUID) exchange.getAttribute("identity.request");
        Reply result;
        try {
            result = route(exchange, request);
        } catch (IllegalArgumentException invalid) {
            result = new Reply(400, "INVALID_REQUEST");
        } catch (RuntimeException error) {
            result = new Reply(503, "UNAVAILABLE");
        }
        LOG.info("identity request={} result={}", request, result.code());
        response.setStatus(result.status());
        response.setContentType("text/plain; charset=UTF-8");
        response.getWriter().write(result.code());
    }

    private record Reply(int status, String code) {}

    private static Map<String, String> form(HttpServletRequest exchange, Set<String> fields) throws IOException {
        String type = exchange.getHeader("Content-Type");
        if (!"application/x-www-form-urlencoded".equalsIgnoreCase(type)) throw new IllegalArgumentException();
        byte[] bytes = exchange.getInputStream().readNBytes(4097);
        if (bytes.length > 4096) throw new IllegalArgumentException();
        var values = new HashMap<String, String>();
        for (String entry : new String(bytes, UTF_8).split("&", -1)) {
            int split = entry.indexOf('=');
            if (split <= 0) throw new IllegalArgumentException();
            String name = entry.substring(0, split);
            String value = URLDecoder.decode(entry.substring(split + 1), UTF_8);
            if (!fields.contains(name) || values.put(name, value) != null || value.indexOf('\uFFFD') >= 0) {
                throw new IllegalArgumentException();
            }
        }
        if (values.size() != fields.size()) throw new IllegalArgumentException();
        return values;
    }

    private Reply route(HttpServletRequest exchange, UUID request) throws IOException {
        if (exchange.getQueryString() != null) return new Reply(404, "NOT_FOUND");
        String path = exchange.getRequestURI();
        if ("GET".equals(exchange.getMethod()) && "/health".equals(path)) {
            return store.ready() ? new Reply(200, "OK") : new Reply(503, "UNAVAILABLE");
        }
        String domain = switch (path) {
            case "/buyer/register", "/buyer/activate", "/buyer/forgot", "/buyer/reset" -> "BUYER";
            case "/merchant/register", "/merchant/activate", "/merchant/forgot", "/merchant/reset" -> "MERCHANT";
            case "/auth/platform/forgot", "/auth/platform/reset" -> "PLATFORM";
            default -> null;
        };
        if (domain == null) return new Reply(404, "NOT_FOUND");
        if (!"POST".equals(exchange.getMethod())) return new Reply(405, "METHOD_NOT_ALLOWED");
        if (path.endsWith("/activate") || path.endsWith("/reset")) {
            var fields = form(exchange, Set.of("token", "password"));
            String password = fields.get("password");
            if (!PasswordPolicy.accepts(password)) return new Reply(400, "INVALID_PASSWORD");
            boolean changed = accounts.change(domain, path.endsWith("/activate"), fields.get("token"), password, request);
            return changed ? new Reply(200, "OK") : new Reply(400, "INVALID_CREDENTIAL");
        }
        Email email = Email.parse(form(exchange, Set.of("email")).get("email"));
        if (path.endsWith("/forgot")) resets.accept(domain, email, request);
        else mail.enqueue(accounts.register(domain, email, request));
        return new Reply(202, "ACCEPTED");
    }
}
