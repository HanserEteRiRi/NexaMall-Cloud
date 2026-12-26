package com.nexamall.identity;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.*;

class WebCorsTest {
    private static final String BUYER = "http://127.0.0.1:9101";
    private static final String TOKEN = "/oauth2/token";
    private static final String KEYS = "/oauth2/jwks";
    private static final String FORM = "application/x-www-form-urlencoded";
    private static final Map<String, String> ORIGINS = Map.of(
            "buyer", BUYER, "merchant", "http://127.0.0.1:9102", "platform", "http://127.0.0.1:9103");

    private static WebBoundary boundary(String dist) {
        return new WebBoundary(null, id -> {
            String area = id.replace("-pc", "");
            return new Clients.Pc(id, area, ORIGINS.get(area) + "/callback", area + "-api", area + ".read");
        }, dist);
    }

    private static MockHttpServletRequest request(String method, String path, String origin) {
        var req = new MockHttpServletRequest(method, path);
        req.setLocalPort(9081);
        req.addHeader("Host", "127.0.0.1:9081");
        if (origin != null) req.addHeader("Origin", origin);
        return req;
    }

    private static MockHttpServletRequest token(String area, String origin) {
        var req = request("POST", TOKEN, origin);
        req.setContentType(FORM + ";charset=UTF-8");
        new Oidc(area).form("sample").forEach(req::setParameter);
        return req;
    }

    private static void check(WebBoundary filter, MockHttpServletRequest req, int status, String allowed)
            throws Exception {
        var res = new MockHttpServletResponse();
        filter.doFilter(req, res, (r, s) -> res.setStatus(204));
        assertEquals(status, res.getStatus());
        assertEquals(allowed, res.getHeader("Access-Control-Allow-Origin"));
        if (allowed != null) assertEquals("Origin", res.getHeader("Vary"));
        assertNull(res.getHeader("Access-Control-Allow-Credentials"));
        assertEquals("no-store", res.getHeader("Cache-Control"));
        assertEquals("no-referrer", res.getHeader("Referrer-Policy"));
        assertNotNull(res.getHeader("X-Request-Id"));
    }

    @Test
    void allThreeClientsMayExchangeAndReadKeysOnlyWhenEnabled() throws Exception {
        for (var entry : ORIGINS.entrySet()) {
            String origin = entry.getValue();
            var exchange = token(entry.getKey(), origin);
            var keys = request("GET", KEYS, origin);
            for (var req : List.of(exchange, keys)) {
                check(boundary(null), req, 403, null);
                check(boundary(" "), req, 403, null);
                check(new WebBoundary(null, id -> null, "dist"), req, 403, null);
                check(boundary("dist"), req, 204, origin);
            }
            exchange.setContentType(FORM);
            check(boundary("dist"), exchange, 204, origin);
        }
    }

    @Test
    void mismatchedOriginsClientsCallbacksAndAmbiguousFieldsAreRejected() throws Exception {
        var filter = boundary("dist");
        for (String origin : List.of("null", "http://localhost:9101", BUYER + "/", "https://127.0.0.1:9101",
                "http://127.0.0.1:9104")) {
            check(filter, request("GET", KEYS, origin), 403, null);
            check(filter, token("buyer", origin), 403, null);
        }
        check(filter, token("merchant", BUYER), 403, null);
        var req = token("buyer", BUYER);
        req.setParameter("redirect_uri", BUYER + "/callback/");
        check(filter, req, 403, null);
        req = token("buyer", BUYER);
        req.addParameter("client_id", "buyer-pc");
        check(filter, req, 403, null);
        req = token("buyer", BUYER);
        req.setContentType("text/plain");
        check(filter, req, 403, null);
    }

    @Test
    void noCredentialsExtraPathsQueriesMethodsOrPreflight() throws Exception {
        var filter = boundary("dist");
        for (String header : List.of("Cookie", "Authorization", "Origin", "Sec-Fetch-Site")) {
            for (var req : List.of(token("buyer", BUYER), request("GET", KEYS, BUYER))) {
                req.addHeader(header, "cross-site");
                check(filter, req, 403, null);
            }
        }
        for (var req : List.of(token("buyer", BUYER), request("GET", KEYS, BUYER))) {
            req.setQueryString("extra=1");
            check(filter, req, 403, null);
        }
        for (String path : List.of("/.well-known/openid-configuration", "/oauth2/authorize", "/csrf",
                "/auth/buyer/password", "/account/buyer/en/devices", TOKEN, KEYS)) {
            check(filter, request("OPTIONS", path, BUYER), 403, null);
            if (!KEYS.equals(path)) check(filter, request("GET", path, BUYER), 403, null);
            if (!TOKEN.equals(path)) {
                var req = token("buyer", BUYER);
                req.setRequestURI(path);
                check(filter, req, 403, null);
            }
        }
    }

    @Test
    void existingSameOriginAndNonBrowserClientsPassThroughWithoutCors() throws Exception {
        for (var filter : List.of(boundary(null), boundary("dist"))) {
            for (var req : List.of(token("buyer", null), token("buyer", SecurityConfig.ISSUER))) {
                req.addHeader("Cookie", "sample=value");
                check(filter, req, 204, null);
            }
        }
    }
}
