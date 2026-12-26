package com.nexamall.fixtures;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

public final class MerchantLab implements AutoCloseable {
    private final String migrationPassword = UUID.randomUUID().toString();
    private final String appPassword = UUID.randomUUID().toString();
    private final EmbeddedPostgres postgres;

    public MerchantLab() throws Exception {
        this(null);
    }

    public MerchantLab(String initialVersion) throws Exception {
        postgres = EmbeddedPostgres.builder()
                .setServerConfig("listen_addresses", "127.0.0.1")
                .setServerConfig("password_encryption", "scram-sha-256")
                .setServerConfig("log_min_messages", "panic")
                .setServerConfig("log_min_error_statement", "panic")
                .setServerConfig("log_error_verbosity", "terse")
                .setDataDirectoryCustomizer(MerchantLab::requirePasswords)
                .start();
        try {
            var admin = new JdbcTemplate(postgres.getPostgresDatabase());
            admin.execute("CREATE ROLE merchant_migrate LOGIN PASSWORD '" + migrationPassword + "'");
            admin.execute("CREATE ROLE merchant_app LOGIN PASSWORD '" + appPassword + "'");
            admin.execute("CREATE DATABASE merchant OWNER merchant_migrate");
            for (String name : List.of("postgres", "template1", "merchant")) {
                admin.execute("REVOKE ALL ON DATABASE " + name + " FROM PUBLIC");
            }
            admin.execute("GRANT CONNECT ON DATABASE merchant TO merchant_app");
            if (initialVersion == null) {
                run("migrate", true);
            } else {
                Flyway.configure().dataSource(url("merchant"), "merchant_migrate", migrationPassword)
                        .cleanDisabled(true).target(initialVersion).load().migrate();
            }
        } catch (Exception | Error failure) {
            postgres.close();
            throw failure;
        }
    }

    // Keep Zonky's bootstrap rules for postgres, but require actual credentials for both service roles.
    private static void requirePasswords(File directory) {
        var path = directory.toPath().resolve("pg_hba.conf");
        try {
            Files.writeString(path, "host all merchant_migrate,merchant_app 127.0.0.1/32 scram-sha-256\n"
                    + Files.readString(path));
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    private String url(String database) {
        return "jdbc:postgresql://127.0.0.1:" + postgres.getPort() + "/" + database;
    }

    public JdbcTemplate db() {
        return new JdbcTemplate(new DriverManagerDataSource(url("merchant"), "merchant_migrate", migrationPassword));
    }

    public JdbcTemplate runtime() {
        return new JdbcTemplate(new DriverManagerDataSource(url("merchant"), "merchant_app", appPassword));
    }

    public DriverManagerDataSource otherDatabase(boolean migration) {
        return migration ? new DriverManagerDataSource(url("postgres"), "merchant_migrate", migrationPassword)
                : new DriverManagerDataSource(url("postgres"), "merchant_app", appPassword);
    }

    public Map<String, String> env() {
        return Map.of("SPRING_DATASOURCE_URL", url("merchant"), "SPRING_DATASOURCE_USERNAME", "merchant_app",
                "SPRING_DATASOURCE_PASSWORD", appPassword, "MERCHANT_MODE", "serve", "MERCHANT_EXIT_ON_EOF", "true");
    }

    public void run(String mode, boolean migrationRole) throws Exception {
        var command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xmx160m", "-XX:ActiveProcessorCount=2", "-jar", System.getProperty("merchant.jar")));
        String target = System.getProperty("coverage.target");
        if (target != null) {
            var directory = Files.createDirectories(Path.of(target, "coverage"));
            String id = "merchant-" + UUID.randomUUID();
            command.add(1, "-javaagent:" + Path.of(target, "tools/agent.jar")
                    + "=includes=com.nexamall.*,append=false,sessionid=" + id
                    + ",destfile=" + directory.resolve(id + ".exec"));
        }
        var builder = new ProcessBuilder(command).redirectErrorStream(true);
        var env = builder.environment();
        env.keySet().removeIf(key -> key.toUpperCase(Locale.ROOT).startsWith("SPRING_")
                || key.toUpperCase(Locale.ROOT).startsWith("MERCHANT_"));
        env.putAll(env());
        env.put("MERCHANT_MODE", mode);
        if (migrationRole) {
            env.put("SPRING_DATASOURCE_USERNAME", "merchant_migrate");
            env.put("SPRING_DATASOURCE_PASSWORD", migrationPassword);
        }
        var child = builder.start();
        try {
            var ready = new CompletableFuture<Boolean>();
            var reader = Thread.startVirtualThread(() -> capture(child, ready));
            boolean started = ready.get(60, TimeUnit.SECONDS);
            if (started) child.getOutputStream().close();
            if (!child.waitFor(20, TimeUnit.SECONDS)) throw new AssertionError("Merchant child did not exit");
            reader.join();
            boolean validRole = mode.equals("migrate") == migrationRole;
            if (started != (validRole && mode.equals("serve")) || (child.exitValue() == 0) != validRole) {
                throw new AssertionError("Unexpected merchant " + mode + " result, ready=" + started
                        + ", exit=" + child.exitValue());
            }
        } finally {
            if (child.isAlive()) child.destroyForcibly().waitFor();
        }
    }

    private static void capture(Process child, CompletableFuture<Boolean> ready) {
        try (var stream = child.inputReader(UTF_8)) {
            String line;
            while ((line = stream.readLine()) != null) {
                if (line.contains("merchant-ready categories=3")) ready.complete(true);
            }
            ready.complete(false);
        } catch (IOException failure) {
            ready.completeExceptionally(failure);
        }
    }

    @Override
    public void close() throws IOException {
        postgres.close();
    }
}
