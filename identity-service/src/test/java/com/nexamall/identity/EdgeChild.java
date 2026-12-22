package com.nexamall.identity;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

final class EdgeChild implements AutoCloseable {
    private static final List<String> PREFIXES = List.of("SPRING_", "IDENTITY_", "TRADE_", "ORDER_", "GATEWAY_", "NM_", "MERCHANT_");
    private final Process process;
    private final Thread reader;
    private final StringBuffer output = new StringBuffer();
    private final CompletableFuture<Integer> ready = new CompletableFuture<>();
    private final int port;
    private volatile boolean readFailed;
    private boolean closed;

    EdgeChild(String service, Map<String, String> options) throws Exception {
        String marker = switch (service) {
            case "merchant" -> "merchant-http";
            case "trade" -> "orders";
            case "gateway" -> "gateway";
            default -> throw new IllegalArgumentException("Unknown edge service");
        };
        var pattern = Pattern.compile(marker + "-ready port=(\\d{1,5})\\b");
        var command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xmx160m", "-XX:ActiveProcessorCount=2", "-jar", System.getProperty(service + ".jar")));
        String target = System.getProperty("coverage.target");
        if (target != null) {
            var directory = Files.createDirectories(Path.of(target, "coverage"));
            String id = service + "-" + UUID.randomUUID();
            command.add(1, "-javaagent:" + Path.of(target, "tools/agent.jar")
                    + "=includes=com.nexamall.*,append=false,sessionid=" + id
                    + ",destfile=" + directory.resolve(id + ".exec"));
        }
        var builder = new ProcessBuilder(command).redirectErrorStream(true);
        var env = builder.environment();
        env.keySet().removeIf(key -> PREFIXES.stream().anyMatch(key.toUpperCase(Locale.ROOT)::startsWith));
        env.putAll(options);
        env.put((service.equals("trade") ? "ORDER" : service.toUpperCase(Locale.ROOT)) + "_EXIT_ON_EOF", "true");
        process = builder.start();
        try {
            reader = Thread.startVirtualThread(() -> capture(pattern));
            port = ready.get(60, TimeUnit.SECONDS);
        } catch (ExecutionException | TimeoutException failure) {
            process.destroyForcibly().waitFor();
            throw new AssertionError(service + " readiness failed: " + failure.getClass().getSimpleName());
        } catch (InterruptedException | RuntimeException | Error failure) {
            process.destroyForcibly().waitFor();
            throw failure;
        }
    }

    private void capture(Pattern pattern) {
        try (var stream = process.inputReader(UTF_8)) {
            String line;
            while ((line = stream.readLine()) != null) {
                output.append(line).append('\n');
                var match = pattern.matcher(line);
                if (match.find()) {
                    int value = Integer.parseInt(match.group(1));
                    if (value > 0 && value <= 65535) ready.complete(value);
                }
            }
        } catch (IOException failure) {
            readFailed = true;
        } finally {
            ready.completeExceptionally(new IOException("Edge output ended before readiness"));
        }
    }

    int port() {
        return port;
    }

    int count(String literal) {
        if (literal.isEmpty()) throw new IllegalArgumentException("Empty log marker");
        String logs = output.toString();
        int hits = 0;
        for (int at = logs.indexOf(literal); at >= 0; at = logs.indexOf(literal, at + literal.length())) hits++;
        return hits;
    }

    boolean contains(String literal) {
        return output.indexOf(literal) >= 0;
    }

    void assertRedacted(String... secrets) {
        for (String secret : secrets) {
            if (contains(secret) || contains(URLEncoder.encode(secret, UTF_8))) {
                throw new AssertionError("Sensitive value in edge child output");
            }
        }
    }

    @Override
    public void close() throws Exception {
        if (closed) return;
        closed = true;
        try {
            if (!process.isAlive()) throw new AssertionError("Edge child exited before EOF");
            process.getOutputStream().close();
            if (!process.waitFor(20, TimeUnit.SECONDS)) throw new AssertionError("Edge child did not exit on EOF");
            reader.join();
            if (readFailed) throw new AssertionError("Incomplete edge child output");
            if (process.exitValue() != 0) throw new AssertionError("Edge child exit code " + process.exitValue());
        } finally {
            if (process.isAlive()) process.destroyForcibly().waitFor();
        }
    }
}
