package com.nexamall.identity;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import com.nexamall.fixtures.TestPki;
import com.nimbusds.jose.jwk.JWKSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

// Explicit Failsafe selection only (-Dit.test=BrowserLab). Ordinary builds do not need Node.
final class BrowserLab {
    private static final String ADDRESS = "dev@example.invalid";

    @Test
    void browserJourney(@TempDir Path directory) throws Exception {
        var web = Path.of("../web").toRealPath();
        var dist = web.resolve("apps/account/dist");
        if (!Files.isRegularFile(dist.resolve("index.html"))) throw new AssertionError("Build account UI first");
        String mode = System.getenv().getOrDefault("PC_MODE", "smoke");
        var pki = new TestPki(directory);
        var secrets = new ArrayList<>(List.of(ADDRESS));
        try (var mail = new TestMailbox(); var lab = new IdentityLab()) {
            var options = new HashMap<>(mail.options());
            options.put("IDENTITY_PORT", "9081");
            options.put("NM_STATUS_PORT", "0");
            options.put("NM_TLS_DIR", pki.dir("identity").toString());
            options.put("NM_ACCOUNT_DIST", dist.toString());
            if (mode.equals("full") || mode.equals("manual")) options.put("IDENTITY_BOOTSTRAP_EMAIL", ADDRESS);
            var app = lab.start(options);
            assertEquals(9081, app.port());
            if (mode.equals("identity")) {
                try (app) {
                    runBrowser(web, mode, app, mail, secrets);
                }
                lab.assertRedacted(secrets.toArray(String[]::new));
                return;
            }
            var key = JWKSet.parse(app.get("/oauth2/jwks").body()).getKeys().getFirst().toRSAKey().toRSAPublicKey();
            var optionsEdge = Map.of("GATEWAY_PORT", "9080", "NM_TLS_DIR", pki.dir("gateway").toString(),
                    "IDENTITY_PORT", app.statusPort(), "IDENTITY_PUBLIC_KEY", Base64.getEncoder().encodeToString(key.getEncoded()));
            var gateway = new EdgeChild("gateway", optionsEdge);
            try (gateway) {
                assertEquals(9080, gateway.port());
                runBrowser(web, mode, app, mail, secrets);
            } finally {
                app.close();
                gateway.assertRedacted(secrets.toArray(String[]::new));
                lab.assertRedacted(secrets.toArray(String[]::new));
            }
        }
    }

    private static void runBrowser(Path web, String mode, IdentityLab.Child app, TestMailbox mail,
                                   List<String> secrets) throws Exception {
        var builder = new ProcessBuilder("node", "tests/lab.mjs").directory(web.toFile())
                .redirectError(ProcessBuilder.Redirect.DISCARD);
        builder.environment().put("PC_MODE", mode);
        var json = JsonMapper.builder().build();
        var child = builder.start();
        // Bound a stalled browser even if the parent thread is blocked reading the command pipe.
        child.onExit().orTimeout(mode.equals("manual") ? 55 : 10, TimeUnit.MINUTES)
                .exceptionally(timeout -> {
                    stopTree(child);
                    return child;
                });
        try (var commands = child.inputReader(UTF_8); var replies = child.outputWriter(UTF_8)) {
            String command;
            while ((command = commands.readLine()) != null && !command.equals("done")) {
                if (command.matches("count [a-z][a-z_-]{0,39}=[0-9]{1,5}")) {
                    System.out.println("pc " + command);
                    continue;
                }
                if ("mail".equals(command)) {
                    var message = mail.take();
                    secrets.add(message.email());
                    secrets.add(message.token());
                    replies.write(json.writeValueAsString(message));
                } else if ("stop-identity".equals(command)) {
                    app.close();
                    replies.write("stopped");
                } else {
                    throw new AssertionError("Unexpected browser command");
                }
                replies.newLine();
                replies.flush();
            }
            if (command == null || !child.waitFor(15, TimeUnit.SECONDS) || child.exitValue() != 0) {
                throw new AssertionError("Browser did not complete successfully");
            }
        } finally {
            stopTree(child);
            child.waitFor();
        }
    }

    private static void stopTree(Process child) {
        if (!child.isAlive()) return;
        child.descendants().forEach(ProcessHandle::destroyForcibly);
        child.destroyForcibly();
    }
}
