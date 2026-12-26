package com.nexamall.identity;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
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
        String gatewayPort = preflight(web, mode);
        var pki = new TestPki(directory);
        var secrets = new ArrayList<>(List.of(ADDRESS));
        try (var mail = new TestMailbox(); var lab = new IdentityLab()) {
            var options = new HashMap<>(mail.options());
            options.put("IDENTITY_PORT", "9081");
            options.put("NM_STATUS_PORT", "0");
            options.put("NM_TLS_DIR", pki.dir("identity").toString());
            options.put("NM_ACCOUNT_DIST", dist.toString());
            if (List.of("accounts", "full", "manual").contains(mode)) options.put("IDENTITY_BOOTSTRAP_EMAIL", ADDRESS);
            boolean business = mode.equals("business");
            boolean orders = business || mode.equals("orders");
            if (orders) options.put("NM_GRPC_PORT", PcOrders.freePort());
            boolean merchant = business || List.of("applications", "review", "staff").contains(mode);
            if (merchant) {
                options.put("IDENTITY_BOOTSTRAP_EMAIL", ADDRESS);
                options.put("NM_MERCHANT_GRPC_PORT", PcOrders.freePort());
            }
            var app = lab.start(options);
            assertEquals(9081, app.port());
            if (mode.equals("identity")) {
                try (app) {
                    runBrowser(web, mode, lab, app, mail, secrets, null, null);
                }
                lab.assertRedacted(secrets.toArray(String[]::new));
                return;
            }
            var key = JWKSet.parse(app.get("/oauth2/jwks").body()).getKeys().getFirst().toRSAKey().toRSAPublicKey();
            String publicKey = Base64.getEncoder().encodeToString(key.getEncoded());
            try (var service = orders ? new PcOrders(lab, pki, publicKey, options.get("NM_GRPC_PORT")) : null;
                    var shops = merchant ? new PcMerchant(pki, publicKey, options.get("NM_MERCHANT_GRPC_PORT"), mail) : null) {
                var optionsEdge = new HashMap<>(Map.of("GATEWAY_PORT", gatewayPort, "NM_TLS_DIR", pki.dir("gateway").toString(),
                        "IDENTITY_PORT", app.statusPort(), "IDENTITY_PUBLIC_KEY", publicKey));
                if (service != null) optionsEdge.put("ORDER_PORT", service.port());
                if (shops != null) {
                    optionsEdge.put("MERCHANT_PORT", shops.port());
                    if (business || mode.equals("review")) shops.stageReviewers(lab);
                    else shops.reviewer(lab, app, mail, ADDRESS, secrets);
                }
                var gateway = new EdgeChild("gateway", optionsEdge);
                try (gateway) {
                    assertEquals(Integer.parseInt(gatewayPort), gateway.port());
                    runBrowser(web, mode, lab, app, mail, secrets, service, shops);
                    if (mode.equals("staff")) shops.assertInvitations();
                    else if (!business && shops != null) {
                        shops.assertApplications(mode.equals("review"));
                        if (mode.equals("review")) shops.assertOperating();
                    }
                } finally {
                    gateway.assertRedacted(secrets.toArray(String[]::new));
                }
            } finally {
                app.close();
                lab.assertRedacted(secrets.toArray(String[]::new));
            }
        }
    }

    private static String preflight(Path web, String mode) throws IOException {
        String port = System.getenv().getOrDefault("PC_GATEWAY_PORT", "9080");
        if (!port.equals("9080") && !port.equals("9082")) {
            throw new IllegalArgumentException("PC_GATEWAY_PORT must be 9080 or 9082");
        }
        for (String area : List.of("buyer", "merchant", "platform")) {
            Path marker = web.resolve("apps/" + area + "-pc/dist/.gateway-origin");
            if (!Files.isRegularFile(marker) || !Files.readString(marker).equals("http://127.0.0.1:" + port)) {
                throw new AssertionError("Rebuild " + area + "-pc with PC_GATEWAY_PORT=" + port);
            }
        }
        if (!mode.equals("identity")) checkAvailable(Integer.parseInt(port));
        for (int listener : List.of(9081, 9101, 9102, 9103)) checkAvailable(listener);
        return port;
    }

    private static void checkAvailable(int port) throws IOException {
        try (var socket = new ServerSocket()) {
            // Linux keeps closed connections in TIME_WAIT across sequential labs.
            // SO_REUSEADDR still rejects a live listener on this exact Linux address.
            socket.setReuseAddress("Linux".equals(System.getProperty("os.name")));
            socket.bind(new InetSocketAddress("127.0.0.1", port));
        } catch (IOException failure) {
            throw new IOException("Loopback port " + port + " unavailable", failure);
        }
    }

    private static void runBrowser(Path web, String mode, IdentityLab lab, IdentityLab.Child app, TestMailbox mail,
                                   List<String> secrets, PcOrders orders, PcMerchant shops) throws Exception {
        boolean interactive = List.of("manual", "business").contains(mode);
        var builder = new ProcessBuilder("node", "tests/lab.mjs").directory(web.toFile())
                .redirectError(ProcessBuilder.Redirect.DISCARD);
        builder.environment().put("PC_MODE", mode);
        var json = JsonMapper.builder().build();
        var child = builder.start();
        // Bound a stalled browser even if the parent thread is blocked reading the command pipe.
        child.onExit().orTimeout(interactive ? 55 : 10, TimeUnit.MINUTES)
                .exceptionally(timeout -> {
                    stopTree(child);
                    return child;
                });
        try (var commands = child.inputReader(UTF_8); var replies = child.outputWriter(UTF_8)) {
            if (orders != null && mode.equals("orders")) {
                secrets.add(orders.password);
                replies.write(orders.password);
                replies.newLine();
                replies.flush();
            }
            String command;
            while ((command = commands.readLine()) != null && !command.equals("done")) {
                if (command.matches("count [a-z][a-z_-]{0,39}=[0-9]{1,5}")) {
                    System.out.println("pc " + command);
                    continue;
                }
                boolean poll = interactive && command.equals("poll-mail");
                if (poll || "mail".equals(command)) {
                    var message = poll ? mail.poll() : mail.take();
                    if (message != null) {
                        secrets.add(message.email());
                        secrets.add(message.token());
                    }
                    replies.write(json.writeValueAsString(message));
                } else if (shops != null && mode.equals("staff") && command.equals("check-team")) {
                    shops.assertTeam();
                    replies.write("checked");
                } else if (shops != null && mode.equals("review") && command.equals("second-reviewer")) {
                    shops.secondReviewer(lab);
                    replies.write("assigned");
                } else if (shops != null && List.of("applications", "staff").contains(mode) && List.of("approve", "reject").contains(command)) {
                    shops.decide(command.equals("approve"));
                    replies.write("decided");
                } else if (orders != null && "stop-orders".equals(command)) {
                    orders.stop();
                    replies.write("stopped");
                } else if (orders != null && "start-orders".equals(command)) {
                    orders.start();
                    replies.write("started");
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
