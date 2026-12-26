import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** One immutable Vite bundle per process. Keep the browser contract in sync with web/scripts/serve.mjs. */
public final class PcServer {
    private static final String LOOPBACK = "127.0.0.1";
    private static final String GATEWAY = "http://127.0.0.1:9080";
    private static final String CSP = "default-src 'none'; base-uri 'none'; frame-ancestors 'none'; "
            + "form-action 'none'; script-src 'self'; style-src 'self'; img-src 'self'; font-src 'self'; "
            + "connect-src 'self' " + GATEWAY + " http://127.0.0.1:9081"
            + "; script-src-elem 'self' 'sha256-J5gdPAhPPbxTJ7uDXwM7N/cfIkgX2H2F+BaV7udymKk='";
    private static final Map<String, String> TYPES = Map.of(
            ".js", "text/javascript", ".css", "text/css", ".woff2", "font/woff2",
            ".png", "image/png", ".svg", "image/svg+xml", ".ico", "image/x-icon",
            ".jpg", "image/jpeg", ".webp", "image/webp", ".avif", "image/avif");
    private static final Pattern NAME = Pattern.compile("[a-zA-Z0-9_-][a-zA-Z0-9_.-]*");
    private static final Pattern ROUTE = Pattern.compile("/(?:[a-zA-Z0-9_-]++/)*+[a-zA-Z0-9_-]*");

    private record Asset(String type, byte[] body) {}

    static InetSocketAddress listener(Map<String, String> env) {
        if (!"9080".equals(env.getOrDefault("PC_GATEWAY_PORT", "9080"))) {
            throw new IllegalArgumentException("PC image requires gateway port 9080");
        }
        String bind = switch (env.getOrDefault("NM_PC_NETWORK", "local")) {
            case "local" -> LOOPBACK;
            case "isolated" -> "0.0.0.0";
            default -> throw new IllegalArgumentException("Unknown PC network");
        };
        int port = switch (env.getOrDefault("PC_AREA", "")) {
            case "buyer" -> 9101;
            case "merchant" -> 9102;
            case "platform" -> 9103;
            default -> throw new IllegalArgumentException("Expected PC_AREA buyer, merchant or platform");
        };
        return new InetSocketAddress(bind, port);
    }

    public static void main(String[] args) throws IOException {
        if (args.length != 0) throw new IllegalArgumentException("No arguments allowed");
        var env = System.getenv();
        var address = listener(env);
        var server = start(address, Path.of("/pages").resolve(env.get("PC_AREA")));
        Runtime.getRuntime().addShutdownHook(new Thread(() -> server.stop(2)));
    }

    static HttpServer startForTest(Path pages, String area) throws IOException {
        var local = listener(Map.of("PC_AREA", area));
        return start(new InetSocketAddress(local.getAddress(), 0), pages.resolve(area));
    }

    private static HttpServer start(InetSocketAddress address, Path dist) throws IOException {
        var files = snapshot(dist);
        var server = HttpServer.create(address, 0);
        String host = LOOPBACK + ":" + server.getAddress().getPort();
        server.createContext("/", exchange -> respond(exchange, host, files));
        server.setExecutor(Thread::startVirtualThread);
        server.start();
        return server;
    }

    private static Map<String, Asset> snapshot(Path dist) throws IOException {
        Path marker = dist.resolve(".gateway-origin");
        if (!Files.isDirectory(dist, NOFOLLOW_LINKS) || !Files.isRegularFile(marker, NOFOLLOW_LINKS)
                || !GATEWAY.equals(Files.readString(marker))) {
            throw new IOException("Missing or mismatched .gateway-origin");
        }
        var files = new HashMap<String, Asset>();
        for (String dir : List.of("", "assets")) {
            Path folder = dist.resolve(dir);
            if (!Files.isDirectory(folder, NOFOLLOW_LINKS)) throw new IOException("Missing assets directory");
            try (var entries = Files.newDirectoryStream(folder)) {
                for (Path path : entries) {
                    String name = path.getFileName().toString();
                    if (!NAME.matcher(name).matches() || !Files.isRegularFile(path, NOFOLLOW_LINKS)) continue;
                    String url = dir.isEmpty() ? "/" + name : "/assets/" + name;
                    int dot = name.lastIndexOf('.');
                    String type = dot < 0 ? null : TYPES.get(name.substring(dot));
                    if (url.equals("/index.html")) type = "text/html; charset=utf-8";
                    else if (type == null || (dir.isEmpty() && !type.startsWith("image/"))) continue;
                    files.put(url, new Asset(type, Files.readAllBytes(path)));
                }
            }
        }
        if (!files.containsKey("/index.html")) throw new IOException("Missing index.html");
        return Map.copyOf(files);
    }

    // No request logging, header forwarding or callback parameter processing.
    private static void respond(HttpExchange exchange, String host, Map<String, Asset> files) throws IOException {
        try (exchange) {
            var headers = exchange.getResponseHeaders();
            headers.set("Cache-Control", "no-store");
            headers.set("Referrer-Policy", "no-referrer");
            headers.set("X-Content-Type-Options", "nosniff");
            headers.set("Content-Security-Policy", CSP);
            var uri = exchange.getRequestURI();
            if (!List.of(host).equals(exchange.getRequestHeaders().get("Host"))
                    || uri.isAbsolute() || uri.getRawAuthority() != null) {
                exchange.sendResponseHeaders(400, -1);
                return;
            }
            boolean head = exchange.getRequestMethod().equals("HEAD");
            if (!head && !exchange.getRequestMethod().equals("GET")) {
                exchange.sendResponseHeaders(405, -1);
                return;
            }
            String path = uri.getRawPath();
            boolean route = !path.equals("/assets") && !path.startsWith("/assets/") && ROUTE.matcher(path).matches();
            Asset asset = files.get(route ? "/index.html" : path);
            if (asset == null) {
                exchange.sendResponseHeaders(404, -1);
                return;
            }
            headers.set("Content-Type", asset.type());
            int size = asset.body().length;
            headers.set("Content-Length", Integer.toString(size));
            exchange.sendResponseHeaders(200, head || size == 0 ? -1 : size);
            if (!head && size > 0) exchange.getResponseBody().write(asset.body());
        }
    }
}
