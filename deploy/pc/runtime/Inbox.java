import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.WRITE;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

/** Lab only. Only this container mounts the private /inbox tmpfs. */
public final class Inbox {
    private static final int LIMIT = 256;
    private static final String TOKEN =
            "[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}\\.[A-Za-z0-9_-]{43}";
    private final Path root;

    Inbox(Path root) throws IOException {
        if (!Files.isDirectory(root, NOFOLLOW_LINKS)) throw new IOException();
        this.root = root;
    }

    public static void main(String[] args) {
        try {
            var inbox = new Inbox(Path.of("/inbox"));
            if (args.length == 0) {
                var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 9600), 16);
                server.createContext("/", exchange -> {
                    try (exchange) {
                        int status = inbox.receive(exchange.getRequestMethod(),
                                exchange.getRequestURI().toString(), exchange.getRequestBody());
                        exchange.sendResponseHeaders(status, -1);
                    }
                });
                server.start();
            } else if (args.length == 1 && args[0].equals("take")) {
                byte[] message = inbox.take(recipient(System.in));
                if (message == null) System.exit(1);
                System.out.write(message);
                if (System.out.checkError()) System.exit(2);
            } else {
                System.exit(2);
            }
        } catch (Exception unavailable) {
            System.exit(2);
        }
    }

    int receive(String method, String uri, InputStream body) {
        if (!"/deliver".equals(uri)) return 404;
        if (!"POST".equals(method)) return 405;
        try {
            byte[] data = body.readNBytes(LIMIT + 1);
            addressOf(data);
            store(data);
            return 204;
        } catch (IllegalArgumentException malformed) {
            return 400;
        } catch (IOException unavailable) {
            return 503;
        }
    }

    static String recipient(InputStream input) throws IOException {
        return key(new String(input.readNBytes(LIMIT), US_ASCII).replaceFirst("\\r?\\n\\z", ""));
    }

    private static String key(String address) {
        String canonical = address.toLowerCase(Locale.ROOT);
        if (!canonical.matches("[a-z0-9_+.-]{1,64}@example\\.invalid")
                || canonical.startsWith(".") || canonical.contains("..") || canonical.contains(".@")) {
            throw new IllegalArgumentException();
        }
        return canonical;
    }

    private static String addressOf(byte[] data) {
        if (data.length > LIMIT) throw new IllegalArgumentException();
        String[] fields = new String(data, US_ASCII).split("\n", -1);
        if (fields.length != 4) throw new IllegalArgumentException();
        boolean valid = switch (fields[0] + "/" + fields[1]) {
            case "BUYER/LOGIN", "MERCHANT/LOGIN" -> fields[3].matches("[0-9]{8}");
            case "BUYER/ACTIVATE", "MERCHANT/ACTIVATE", "BUYER/RESET", "MERCHANT/RESET",
                    "PLATFORM/RESET", "PLATFORM/INVITE", "MERCHANT/STAFF" -> fields[3].matches(TOKEN);
            default -> false;
        };
        if (!valid) throw new IllegalArgumentException();
        return key(fields[2]);
    }

    // Serialize independent exec processes as well as in-process callers. No address in file names.
    private FileChannel mutex() throws IOException {
        return FileChannel.open(root.resolve(".lock"), CREATE, WRITE, NOFOLLOW_LINKS);
    }

    private synchronized void store(byte[] data) throws IOException {
        try (var channel = mutex(); var _ = channel.lock(); var files = Files.list(root)) {
            long next = files.map(path -> path.getFileName().toString())
                    .filter(name -> name.matches("[0-9]{16}"))
                    .mapToLong(Long::parseLong).max().orElse(0) + 1;
            if (next >= 10_000_000_000_000_000L) throw new IOException();
            Path temp = Files.createTempFile(root, ".delivery-", ".tmp");
            try {
                Files.write(temp, data, WRITE, NOFOLLOW_LINKS);
                Files.move(temp, root.resolve(String.format(Locale.ROOT, "%016d", next)),
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            } finally {
                Files.deleteIfExists(temp);
            }
        }
    }

    synchronized byte[] take(String address) throws IOException {
        String target = key(address);
        try (var channel = mutex(); var _ = channel.lock(); var files = Files.list(root)) {
            for (Path file : files.filter(path -> path.getFileName().toString().matches("[0-9]{16}"))
                    .sorted().toList()) {
                if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) throw new IOException();
                byte[] data;
                try (var input = Files.newInputStream(file, NOFOLLOW_LINKS)) {
                    data = input.readNBytes(LIMIT + 1);
                }
                if (target.equals(addressOf(data))) {
                    Files.delete(file);
                    return data;
                }
            }
            return null;
        }
    }
}
