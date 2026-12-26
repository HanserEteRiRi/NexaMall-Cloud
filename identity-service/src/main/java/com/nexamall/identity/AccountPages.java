package com.nexamall.identity;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Pattern;

import jakarta.servlet.*;
import jakarta.servlet.http.*;

/** Snapshot a trusted Vite build once. No request value is ever resolved on disk. */
final class AccountPages {
    private static final String HTML = "text/html;charset=UTF-8";
    private static final String POLICY = "default-src 'none'; script-src 'self'; style-src 'self';"
            + " img-src 'self'; connect-src 'self'; font-src 'self'; base-uri 'none';"
            + " frame-ancestors 'none'; form-action 'self'; object-src 'none'";
    private static final Pattern PAGE = Pattern.compile(
            "/account/(?:(?:buyer|merchant)/(?:zh-CN|ja|en)/(?:register|activate|disable)"
            + "|platform/(?:zh-CN|ja|en)/(?:accept|invite)"
            + "|(?:buyer|merchant|platform)/(?:zh-CN|ja|en)/(?:login|forgot|reset|devices|enroll))");
    private static final Pattern ASSET = Pattern.compile("[a-zA-Z0-9_-]+-[a-zA-Z0-9_-]{8,}\\.(?:js|css)");
    private final byte[] index;
    private final Map<String, byte[]> assets = new HashMap<>();

    AccountPages(String directory) throws IOException {
        if (directory == null || directory.isBlank()) {
            index = null;
            return;
        }
        Path root = Path.of(directory);
        Path files = root.resolve("assets");
        Path entry = root.resolve("index.html");
        if (!root.isAbsolute() || !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)
                || !Files.isDirectory(files, LinkOption.NOFOLLOW_LINKS)
                || !Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("Expected absolute NM_ACCOUNT_DIST with index.html and assets");
        }
        index = Files.readAllBytes(entry);
        try (var entries = Files.newDirectoryStream(files)) {
            for (var file : entries) {
                String name = Objects.requireNonNull(file.getFileName()).toString();
                if (ASSET.matcher(name).matches() && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                    assets.put("/account/assets/" + name, Files.readAllBytes(file));
                }
            }
        }
        if (assets.keySet().stream().noneMatch(name -> name.endsWith(".js"))) {
            throw new IllegalArgumentException("Missing account script");
        }
    }

    void serve(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        var req = (HttpServletRequest) request;
        var res = (HttpServletResponse) response;
        String path = req.getRequestURI();
        if (index != null && "GET".equals(req.getMethod()) && req.getQueryString() == null) {
            if (PAGE.matcher(path).matches()) {
                send(res, HTML, index);
                return;
            }
            byte[] asset = assets.get(path);
            if (asset != null) {
                send(res, path.endsWith(".js") ? "text/javascript" : "text/css", asset);
                return;
            }
        }
        chain.doFilter(request, response);
    }

    // Only after ProtocolBoundary has validated the entire request and set 401.
    void recovery(HttpServletRequest req, HttpServletResponse res) throws IOException {
        String accept = req.getHeader("Accept");
        if (index != null && "navigate".equals(req.getHeader("Sec-Fetch-Mode"))
                && "document".equals(req.getHeader("Sec-Fetch-Dest"))
                && accept != null && Arrays.stream(accept.split(",")).anyMatch(v -> "text/html".equals(v.trim()))) {
            send(res, HTML, index);
        }
    }

    private static void send(HttpServletResponse res, String type, byte[] body) throws IOException {
        res.setHeader("Content-Security-Policy", POLICY);
        res.setHeader("X-Frame-Options", "DENY");
        res.setHeader("X-Content-Type-Options", "nosniff");
        res.setContentType(type);
        res.setContentLength(body.length);
        res.getOutputStream().write(body);
    }
}
