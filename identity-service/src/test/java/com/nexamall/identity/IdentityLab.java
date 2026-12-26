package com.nexamall.identity;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ProxySelector;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

final class IdentityLab implements AutoCloseable {
    final String signingKey = generateSigningKey();
    final String wrapKey = Base64.getEncoder().encodeToString(new SecureRandom().generateSeed(32));
    private final List<String> keys = new java.util.concurrent.CopyOnWriteArrayList<>();
    private final String migrationPassword = UUID.randomUUID().toString();
    private final String appPassword = UUID.randomUUID().toString();
    private final EmbeddedPostgres postgres;
    private final List<Child> children = new java.util.concurrent.CopyOnWriteArrayList<>();

    IdentityLab() throws IOException {
        this(null);
    }

    IdentityLab(String target) throws IOException {
        postgres = EmbeddedPostgres.builder()
                .setServerConfig("listen_addresses", "127.0.0.1")
                .setServerConfig("log_min_messages", "panic")
                .setServerConfig("log_min_error_statement", "panic")
                .setServerConfig("log_error_verbosity", "terse")
                .setDataDirectoryCustomizer(IdentityLab::requirePasswords)
                .start();
        try {
            var admin = new JdbcTemplate(postgres.getPostgresDatabase());
            admin.execute("CREATE ROLE identity_migrate LOGIN PASSWORD '" + migrationPassword + "'");
            admin.execute("CREATE ROLE identity_app LOGIN PASSWORD '" + appPassword + "'");
            admin.execute("CREATE DATABASE identity OWNER identity_migrate");
            for (String name : List.of("postgres", "template1", "identity")) {
                admin.execute("REVOKE ALL ON DATABASE " + name + " FROM PUBLIC");
            }
            admin.execute("GRANT CONNECT ON DATABASE identity TO identity_app");
            migrate(target);
        } catch (RuntimeException | Error failure) {
            postgres.close();
            throw failure;
        }
    }

    int migrate(String target) {
        var config = Flyway.configure().dataSource(db().getDataSource()).locations("classpath:db/migration");
        if (target != null) config.target(target);
        return config.load().migrate().migrationsExecuted;
    }

    private static String generateSigningKey() {
        try {
            var generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            return Base64.getEncoder().encodeToString(generator.generateKeyPair().getPrivate().getEncoded());
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException(failure);
        }
    }

    // Keep Zonky's bootstrap rules for postgres, but require actual credentials for both service roles.
    private static void requirePasswords(File directory) {
        var path = directory.toPath().resolve("pg_hba.conf");
        try {
            Files.writeString(path, "host all identity_migrate,identity_app,identity_seed 127.0.0.1/32 scram-sha-256\n"
                    + Files.readString(path));
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    private String url(String database) {
        return "jdbc:postgresql://127.0.0.1:" + postgres.getPort() + "/" + database;
    }

    JdbcTemplate db() {
        return new JdbcTemplate(new DriverManagerDataSource(url("identity"), "identity_migrate", migrationPassword));
    }

    JdbcTemplate runtime() {
        return new JdbcTemplate(new DriverManagerDataSource(url("identity"), "identity_app", appPassword));
    }

    Map<String, String> preparation() throws IOException {
        String password = UUID.randomUUID().toString();
        var admin = new JdbcTemplate(postgres.getPostgresDatabase());
        admin.execute("CREATE ROLE identity_seed LOGIN PASSWORD '" + password + "'");
        db().execute(Files.readString(Path.of("../deploy/pc/grants/identity.sql")));
        return Map.of("SPRING_DATASOURCE_URL", url("identity"), "SPRING_DATASOURCE_USERNAME", "identity_seed",
                "SPRING_DATASOURCE_PASSWORD", password, "PC_BUYER_ID", UUID.randomUUID().toString(),
                "PC_REVIEWER_ID", UUID.randomUUID().toString());
    }

    DriverManagerDataSource otherDatabase(boolean migration) {
        return migration ? new DriverManagerDataSource(url("postgres"), "identity_migrate", migrationPassword)
                : new DriverManagerDataSource(url("postgres"), "identity_app", appPassword);
    }

    Child start() throws Exception {
        return start(Map.of());
    }

    Child start(Map<String, String> options) throws Exception {
        var command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xmx160m", "-XX:ActiveProcessorCount=2", "-jar", System.getProperty("identity.jar")));
        String target = System.getProperty("coverage.target");
        if (target != null) {
            var directory = Files.createDirectories(Path.of(target, "coverage"));
            String id = "identity-" + UUID.randomUUID();
            command.add(1, "-javaagent:" + Path.of(target, "tools/agent.jar")
                    + "=includes=com.nexamall.*,append=false,sessionid=" + id
                    + ",destfile=" + directory.resolve(id + ".exec"));
        }
        var builder = new ProcessBuilder(command).redirectErrorStream(true);
        var env = builder.environment();
        env.keySet().removeIf(key -> key.startsWith("SPRING_") || key.startsWith("IDENTITY_") || key.startsWith("NM_"));
        env.put("IDENTITY_SIGNING_KEY", signingKey);
        env.put("IDENTITY_WRAP_KEY", wrapKey);
        env.putAll(options);
        for (String name : List.of("IDENTITY_SIGNING_KEY", "IDENTITY_WRAP_KEY")) {
            String value = env.get(name);
            if (!value.isBlank()) keys.add(value);
        }
        env.put("SPRING_DATASOURCE_URL", url("identity"));
        env.put("SPRING_DATASOURCE_USERNAME", "identity_app");
        env.put("SPRING_DATASOURCE_PASSWORD", appPassword);
        env.putIfAbsent("IDENTITY_PORT", "0");
        env.put("IDENTITY_EXIT_ON_EOF", "true");
        var child = new Child(builder.start());
        children.add(child);
        try {
            child.port = child.ready.get(60, TimeUnit.SECONDS);
        } catch (ExecutionException | TimeoutException failure) {
            throw new AssertionError("Identity readiness failed: " + child.failureType(failure));
        }
        return child;
    }

    void assertRedacted(String... secrets) {
        for (var child : children) {
            String logs = child.output.toString();
            for (String secret : secrets) {
                if (logs.contains(secret) || logs.contains(URLEncoder.encode(secret, UTF_8))) {
                    throw new AssertionError("Sensitive value in identity child output");
                }
            }
        }
    }

    @Override
    public void close() throws Exception {
        try (postgres) {
            for (var child : children) child.close();
            assertRedacted(keys.toArray(String[]::new));
            assertRedacted(migrationPassword, appPassword, "redaction-probe", "PSQLException", "isolated audit failure");
        }
    }

    static final class Child implements AutoCloseable {
        private static final Pattern READY = Pattern.compile("identity-ready port=(\\d+)");
        private static final Pattern FAILURE = Pattern.compile("\\b([A-Z][a-zA-Z0-9]{0,80}(?:Exception|Error))\\b");
        private final Process process;
        private final Thread reader;
        private final StringBuffer output = new StringBuffer();
        private final CompletableFuture<Integer> ready = new CompletableFuture<>();
        private final HttpClient http = HttpClient.newBuilder().proxy(ProxySelector.of(null))
                .connectTimeout(Duration.ofSeconds(5)).build();
        private int port;

        private Child(Process process) {
            this.process = process;
            reader = Thread.startVirtualThread(() -> {
                try (var stream = process.inputReader(UTF_8)) {
                    String line;
                    while ((line = stream.readLine()) != null) {
                        output.append(line).append('\n');
                        var match = READY.matcher(line);
                        if (match.find()) ready.complete(Integer.parseInt(match.group(1)));
                    }
                    ready.completeExceptionally(new IOException("Identity process exited before readiness"));
                } catch (IOException failure) {
                    ready.completeExceptionally(failure);
                }
            });
        }

        private String failureType(Exception failure) {
            String type = failure.getClass().getSimpleName();
            var match = FAILURE.matcher(output.toString());
            while (match.find()) type = match.group(1);
            return type;
        }

        boolean contains(String literal) {
            return output.indexOf(literal)>=0;
        }

        int port() {
            return port;
        }

        String statusPort() {
            var marker = Pattern.compile("status-ready port=(\\d+)").matcher(output.toString());
            if (!marker.find()) throw new AssertionError("Identity status listener unavailable");
            return marker.group(1);
        }

        long pid() {
            return process.pid();
        }

        private HttpRequest.Builder request(String path) {
            return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(20));
        }

        HttpResponse<String> get(String path) throws IOException, InterruptedException {
            return http.send(request(path).GET().build(), HttpResponse.BodyHandlers.ofString(UTF_8));
        }

        HttpResponse<String> post(String path, Map<String, String> form) throws IOException, InterruptedException {
            String body = form.entrySet().stream().map(entry ->
                    URLEncoder.encode(entry.getKey(), UTF_8) + "=" + URLEncoder.encode(entry.getValue(), UTF_8))
                    .collect(Collectors.joining("&"));
            var request = request(path).header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(body, UTF_8)).build();
            return http.send(request, HttpResponse.BodyHandlers.ofString(UTF_8));
        }

        @Override
        public void close() throws Exception {
            try (http) {
                if (process.isAlive()) {
                    process.getOutputStream().close();
                    if (!process.waitFor(15, TimeUnit.SECONDS)) {
                        process.destroyForcibly().waitFor();
                        throw new AssertionError("Identity did not exit on EOF");
                    }
                }
                reader.join();
            } finally {
                if (process.isAlive()) process.destroyForcibly();
            }
        }
    }
}
