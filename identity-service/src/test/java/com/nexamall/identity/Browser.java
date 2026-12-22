package com.nexamall.identity;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.IOException;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.HttpCookie;
import java.net.ProxySelector;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.stream.Collectors;

final class Browser implements AutoCloseable {
    private final CookieManager cookies = new CookieManager(null, (uri, cookie) -> {
        // Browser-style Cookie headers even when the server specifies Max-Age.
        cookie.setVersion(0);
        return CookiePolicy.ACCEPT_ORIGINAL_SERVER.shouldAccept(uri, cookie);
    });
    private final HttpClient client = HttpClient.newBuilder().proxy(ProxySelector.of(null))
            .cookieHandler(cookies).followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofSeconds(5)).build();

    String cookie(String name) {
        return cookies.getCookieStore().getCookies().stream().filter(c -> c.getName().equals(name))
                .map(HttpCookie::getValue).findFirst().orElseThrow();
    }

    private HttpRequest.Builder request(IdentityLab.Child app, String path) {
        if (!path.startsWith("/")) throw new IllegalArgumentException("Expected absolute path");
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + path))
                .timeout(Duration.ofSeconds(20));
    }

    HttpResponse<String> get(IdentityLab.Child app, String path) throws IOException, InterruptedException {
        return client.send(request(app, path).GET().build(), HttpResponse.BodyHandlers.ofString(UTF_8));
    }

    int resource(IdentityLab.Child app, String area, String access) throws Exception {
        return client.send(request(app,"/auth/"+area+"/resource").header("Authorization","Bearer "+access)
                .GET().build(),HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    HttpResponse<String> post(IdentityLab.Child app, String path, Map<String, String> fields)
            throws IOException, InterruptedException {
        var csrf = get(app, "/csrf");
        if (csrf.statusCode() != 200 || csrf.body().isBlank()) throw new AssertionError("Missing CSRF token");
        return submit(request(app, path).header("X-XSRF-TOKEN", csrf.body()), fields);
    }

    HttpResponse<String> postWithoutCsrf(IdentityLab.Child app, String path, Map<String, String> fields)
            throws IOException, InterruptedException {
        return submit(request(app, path), fields);
    }

    private HttpResponse<String> submit(HttpRequest.Builder request, Map<String, String> fields)
            throws IOException, InterruptedException {
        String form = fields.entrySet().stream().map(e ->
                URLEncoder.encode(e.getKey(), UTF_8) + "=" + URLEncoder.encode(e.getValue(), UTF_8))
                .collect(Collectors.joining("&"));
        return client.send(request.header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form, UTF_8)).build(), HttpResponse.BodyHandlers.ofString(UTF_8));
    }

    @Override
    public void close() {
        client.close();
    }
}
