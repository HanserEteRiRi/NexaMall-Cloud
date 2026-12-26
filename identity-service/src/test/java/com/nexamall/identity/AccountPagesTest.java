package com.nexamall.identity;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.*;
import java.util.List;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.*;

class AccountPagesTest {
    @TempDir Path root;

    private AccountPages build() throws Exception {
        Files.writeString(root.resolve("index.html"), "account");
        Path assets = Files.createDirectory(root.resolve("assets"));
        Files.writeString(assets.resolve("index-Abc_12-3.js"), "script");
        Files.writeString(assets.resolve("index-abcd1234.css"), "style");
        Files.writeString(assets.resolve("debug.js"), "ignore");
        Files.writeString(assets.resolve("index-abcd1234.js.map"), "ignore");
        return new AccountPages(root.toString());
    }

    private static MockHttpServletResponse request(AccountPages pages, String method, String path, String query)
            throws Exception {
        var req = new MockHttpServletRequest(method, "/account/" + path);
        req.setQueryString(query);
        var res = new MockHttpServletResponse();
        pages.serve(req, res, (r,s) -> ((HttpServletResponse) s).setStatus(404));
        return res;
    }

    @Test
    void onlyExplicitPagesAndBuildAssetsArePublic() throws Exception {
        var pages = build();
        for (String path : List.of("buyer/zh-CN/register", "merchant/ja/activate", "platform/en/accept",
                "platform/zh-CN/invite", "buyer/ja/devices", "merchant/en/login", "platform/en/reset")) {
            var res = request(pages, "GET", path, null);
            assertEquals("account", res.getContentAsString());
            assertEquals("DENY", res.getHeader("X-Frame-Options"));
            assertTrue(res.getHeader("Content-Security-Policy").contains("script-src 'self'"));
        }
        assertEquals("text/javascript", request(pages, "GET", "assets/index-Abc_12-3.js", null).getContentType());
        assertEquals("text/css", request(pages, "GET", "assets/index-abcd1234.css", null).getContentType());
        for (String path : List.of("platform/en/register", "platform/en/activate", "buyer/en/invite",
                "merchant/en/accept", "buyer/fr/login", "buyer/en/login/", "assets/debug.js",
                "assets/index-abcd1234.js.map", "assets/", "assets/../index.html", "index.html")) {
            assertEquals(404, request(pages, "GET", path, null).getStatus(), path);
        }
        assertEquals(404, request(pages, "POST", "buyer/en/login", null).getStatus());
        assertEquals(404, request(pages, "GET", "buyer/en/login", "next=/").getStatus());
        assertEquals(404, request(new AccountPages(null), "GET", "buyer/en/login", null).getStatus());
        assertThrows(IllegalArgumentException.class, () -> new AccountPages("dist"));
    }

    @Test
    void recoveryPreservesUnauthorizedStatusWithoutReflectingParameters() throws Exception {
        var pages = build();
        var req = new MockHttpServletRequest("GET", "/oauth2/authorize");
        req.setQueryString("client_id=buyer-pc");
        var res = new MockHttpServletResponse();
        res.setStatus(401);
        req.addHeader("Accept", "text/html,application/xhtml+xml");
        pages.recovery(req, res);
        assertEquals(0, res.getContentAsByteArray().length);
        req.addHeader("Sec-Fetch-Mode", "navigate");
        req.addHeader("Sec-Fetch-Dest", "document");
        new AccountPages(null).recovery(req, res);
        assertEquals(0, res.getContentAsByteArray().length);
        pages.recovery(req, res);
        assertEquals(401, res.getStatus());
        assertNull(res.getHeader("Location"));
        assertEquals("account", res.getContentAsString());
    }
}
