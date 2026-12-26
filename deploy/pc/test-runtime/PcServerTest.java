import static java.nio.charset.StandardCharsets.US_ASCII;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Run with plain javac/java. No fixed ports, external services or test framework required. */
public final class PcServerTest {
    private static final String GATEWAY = "http://127.0.0.1:9080";
    private static final List<String> AREAS = List.of("buyer", "merchant", "platform");

    public static void main(String[] args) throws IOException {
        for (var invalid : List.of(Map.<String, String>of(), Map.of("PC_AREA", "../buyer"),
                Map.of("PC_AREA", "buyer", "NM_PC_NETWORK", "other"),
                Map.of("PC_AREA", "merchant", "PC_GATEWAY_PORT", "9082"))) {
            try {
                PcServer.listener(invalid);
                throw new AssertionError("Accepted invalid configuration");
            } catch (IllegalArgumentException expected) {
                // Rejected before binding.
            }
        }
        Path pages = Files.createTempDirectory("pc-server-");
        try {
            for (String area : AREAS) {
                int port = 9101 + AREAS.indexOf(area);
                var local = PcServer.listener(Map.of("PC_AREA", area));
                var isolated = PcServer.listener(Map.of("PC_AREA", area, "NM_PC_NETWORK", "isolated"));
                check(local.getAddress().isLoopbackAddress() && local.getPort() == port, "local listener");
                check(isolated.getAddress().isAnyLocalAddress() && isolated.getPort() == port, "isolated listener");
                Path dist = pages.resolve(area);
                Files.createDirectories(dist.resolve("assets"));
                Files.writeString(dist.resolve(".gateway-origin"), GATEWAY);
                Files.writeString(dist.resolve("index.html"), "<main>" + area + "</main>");
                Files.writeString(dist.resolve("assets/" + area + "-X.js"), "export {}");
                Files.writeString(dist.resolve("assets/debug.js.map"), "{}");
                Files.writeString(dist.resolve("private.js"), "excluded");
                Files.writeString(dist.resolve("logo.svg"), "<svg/>");
            }
            for (String area : AREAS) testArea(pages, area);
            Path marker = pages.resolve("buyer/.gateway-origin");
            Files.delete(marker);
            rejectBuild(pages);
            for (String invalid : List.of("http://127.0.0.1:9082", GATEWAY + "\n", "")) {
                Files.writeString(marker, invalid);
                rejectBuild(pages);
            }
            Files.writeString(marker, GATEWAY);
            Files.delete(pages.resolve("buyer/index.html"));
            rejectBuild(pages);
        } finally {
            try (var paths = Files.walk(pages)) {
                for (Path file : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(file);
            }
        }
        System.out.println("PC runtime passed: buyer, merchant, platform, invalid configurations and builds");
    }

    private static void rejectBuild(Path pages) throws IOException {
        try {
            PcServer.startForTest(pages, "buyer").stop(0);
            throw new AssertionError("Accepted invalid build");
        } catch (IOException expected) {
            check(expected.getMessage().contains(".gateway-origin") || expected.getMessage().contains("index.html"),
                    "Unexpected startup error");
        }
    }

    private static void testArea(Path pages, String area) throws IOException {
        var server = PcServer.startForTest(pages, area);
        try {
            var address = server.getAddress();
            check(address.getAddress().isLoopbackAddress(), "test loopback");
            String host = "127.0.0.1:" + address.getPort();
            String js = "/assets/" + area + "-X.js";
            Files.writeString(pages.resolve(area).resolve("assets/" + area + "-X.js"), "changed");
            for (String path : List.of("/", "/connect", "/orders/detail-1/", "/callback?code=synthetic",
                    "/index.html")) {
                request(address, host, "GET", path, 200, "<main>" + area + "</main>", "text/html; charset=utf-8");
            }
            request(address, host, "GET", js, 200, "export {}", "text/javascript");
            request(address, host, "HEAD", js, 200, "export {}", "text/javascript");
            request(address, host, "GET", "/logo.svg", 200, "<svg/>", "image/svg+xml");
            for (String other : AREAS) {
                if (other.equals(area)) continue;
                request(address, host, "GET", "/assets/" + other + "-X.js", 404, "", null);
                request(address, host, "GET", "/" + other + "/index.html", 404, "", null);
            }
            for (String path : List.of("/assets", "/assets/", "/assets/missing", "/assets/debug.js.map",
                    "/.gateway-origin", "/private.js", "/%2Findex.html", "/assets/../index.html")) {
                request(address, host, "GET", path, 404, "", null);
            }
            request(address, host, "POST", "/", 405, "", null);
            request(address, "localhost:" + address.getPort(), "GET", "/", 400, "", null);
            request(address, "127.0.0.1:9081", "GET", "/", 400, "", null);
        } finally {
            server.stop(0);
        }
    }

    // Raw HTTP keeps Host under test control without changing JVM-wide HttpClient restrictions.
    private static void request(InetSocketAddress address, String host, String method, String path,
            int status, String content, String type) throws IOException {
        try (var socket = new Socket()) {
            socket.connect(address, 3000);
            socket.setSoTimeout(5000);
            String request = method + " " + path + " HTTP/1.1\r\nHost: " + host
                    + "\r\nCookie: test=synthetic\r\nAuthorization: Bearer synthetic\r\nConnection: close\r\n\r\n";
            socket.getOutputStream().write(request.getBytes(US_ASCII));
            String response = new String(socket.getInputStream().readAllBytes(), US_ASCII);
            String[] parts = response.split("\r\n\r\n", 2);
            check(parts.length == 2 && parts[0].startsWith("HTTP/1.1 " + status + " "), "HTTP status " + status);
            String headers = parts[0].toLowerCase(Locale.ROOT) + "\r\n";
            check(!response.contains("synthetic") && !headers.contains("set-cookie:"), "credential reflection");
            check(headers.contains("\r\ncache-control: no-store\r\n")
                    && headers.contains("\r\nreferrer-policy: no-referrer\r\n")
                    && headers.contains("\r\nx-content-type-options: nosniff\r\n")
                    && headers.contains("\r\ncontent-security-policy: default-src 'none'; base-uri 'none'; "
                            + "frame-ancestors 'none'; form-action 'none'; script-src 'self'; style-src 'self'; "
                            + "img-src 'self'; font-src 'self'; connect-src 'self' " + GATEWAY
                            + " http://127.0.0.1:9081; script-src-elem 'self' 'sha256-j5gdpahppbxtj7udxwm7n/cfikgx2h2f+bav7udymkk='\r\n"), "browser headers");
            check(parts[1].equals(method.equals("HEAD") ? "" : content), "response body");
            if (type != null) {
                check(headers.contains("\r\ncontent-type: " + type + "\r\n"), "content type");
                check(headers.contains("\r\ncontent-length: " + content.length() + "\r\n"), "content length");
            }
        }
    }

    private static void check(boolean passed, String message) {
        if (!passed) throw new AssertionError(message);
    }
}
