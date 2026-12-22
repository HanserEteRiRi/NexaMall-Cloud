package com.nexamall.identity;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.Socket;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class IdentityRaceIT {
    private static final String ADDRESS = "race+buyer@example.invalid";
    private static final Map<String, String> EMAIL = Map.of("email", ADDRESS);
    private static final String REGISTER = "/buyer/register";
    private static final String ACTIVATE = "/buyer/activate";
    private static final String FORGOT = "/buyer/forgot";
    private static final String RESET = "/buyer/reset";

    @Test
    void twoProcessesQueueRegistrationActivationAndResendOnTheSameAccount() throws Exception {
        try (var lab = new IdentityLab(); var mail = new TestMailbox()) {
            var db = lab.db();
            String first = "Winner-A9!" + UUID.randomUUID();
            String second = "Winner-B8!" + UUID.randomUUID();
            String resetA = "Fresh-A7!" + UUID.randomUUID();
            String resetB = "Fresh-B6!" + UUID.randomUUID();
            String activation;
            String old;
            String replacement;
            try (var a = lab.start(mail.options()); var b = lab.start(mail.options())) {
                assertNotEquals(a.pid(), b.pid());
                var registrations = race(db, "LOCK TABLE identity.account IN SHARE MODE",
                        () -> a.post(REGISTER, EMAIL), () -> b.post(REGISTER, EMAIL));
                for (var response : registrations) check(response, 202, "ACCEPTED");
                activation = mail.take().token();
                assertEquals(1, mail.count());
                assertEquals(1, count(db, "SELECT count(*) FROM identity.account"));
                assertEquals(1, audits(db, "REGISTERED"));
                assertEquals(1, challenges(db, "ACTIVATE", "ISSUED"));

                var activations = race(db, "SELECT id FROM identity.account FOR UPDATE",
                        () -> a.post(ACTIVATE, form(activation, first)),
                        () -> b.post(ACTIVATE, form(activation, second)));
                int winner = activations.getFirst().statusCode() == 200 ? 0 : 1;
                check(activations.get(winner), 200, "OK");
                check(activations.get(1 - winner), 400, "INVALID_CREDENTIAL");
                assertEquals(1, audits(db, "ACTIVATED"));
                assertEquals(1, challenges(db, "ACTIVATE", "USED"));
                assertEquals(0, challenges(db, "ACTIVATE", "ISSUED"));
                String current = winner == 0 ? first : second;
                String other = winner == 0 ? second : first;
                password(db, 1, current, other);

                check(a.post(FORGOT, EMAIL), 202, "ACCEPTED");
                old = mail.take().token();
                assertEquals(1, db.update("""
                        UPDATE identity.challenge SET issued_at=issued_at-interval '90 seconds',
                            expires_at=expires_at-interval '90 seconds' WHERE purpose='RESET' AND state='ISSUED'
                        """));
                // The resend is first in the row-lock queue, before the old credential is submitted.
                var interleaving = race(db, "SELECT id FROM identity.account FOR UPDATE",
                        () -> a.post(FORGOT, EMAIL), () -> b.post(RESET, form(old, other)));
                check(interleaving.getFirst(), 202, "ACCEPTED");
                check(interleaving.getLast(), 400, "INVALID_CREDENTIAL");
                replacement = mail.take().token();
                assertFalse(old.equals(replacement));
                assertEquals(3, mail.count());
                assertEquals(1, challenges(db, "RESET", "REPLACED"));
                assertEquals(1, challenges(db, "RESET", "ISSUED"));
                assertEquals(0, audits(db, "RESET"));
                password(db, 1, current, other);
                // Unlike activation, reset leaves the account ACTIVE. Only credential consumption guards this race.
                var resets = race(db, "SELECT id FROM identity.account FOR UPDATE",
                        () -> a.post(RESET, form(replacement, resetA)),
                        () -> b.post(RESET, form(replacement, resetB)));
                int changed = resets.getFirst().statusCode() == 200 ? 0 : 1;
                check(resets.get(changed), 200, "OK");
                check(resets.get(1 - changed), 400, "INVALID_CREDENTIAL");
                password(db, 2, changed == 0 ? resetA : resetB, changed == 0 ? resetB : resetA);
                assertFalse(PasswordPolicy.matches(current,
                        db.queryForObject("SELECT password_hash FROM identity.account", String.class)));
                assertEquals(1, challenges(db, "RESET", "USED"));
                assertEquals(0, challenges(db, "RESET", "ISSUED"));
                assertEquals(1, audits(db, "RESET"));
            }
            lab.assertRedacted(ADDRESS, first, second, resetA, resetB, activation, old, replacement);
            System.out.println("M7-A.5 queuedPairs=4 registered=1 activated=1 replaced=1 reset=1 version=2");
        }
    }

    @Test
    void rolledBackRegistrationNeverHandsOffMailOrLeaksAnException() throws Exception {
        try (var lab = new IdentityLab(); var mail = new TestMailbox()) {
            var db = lab.db();
            db.execute("""
                    CREATE FUNCTION identity.reject_issue() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN RAISE EXCEPTION 'redaction-probe %', NEW.account_id; END;
                    $$
                    """);
            db.execute("""
                    CREATE TRIGGER reject_issue BEFORE INSERT ON identity.audit
                    FOR EACH ROW WHEN (NEW.event='ACTIVATE_ISSUED') EXECUTE FUNCTION identity.reject_issue()
                    """);
            try (var app = lab.start(mail.options())) {
                check(app.post(REGISTER, EMAIL), 503, "UNAVAILABLE");
                for (String table : List.of("account", "challenge", "audit")) {
                    assertEquals(0, count(db, "SELECT count(*) FROM identity." + table));
                }
                db.execute("DROP TRIGGER reject_issue ON identity.audit");
                check(app.post(REGISTER, EMAIL), 202, "ACCEPTED");
                String token = mail.take().token();
                assertEquals(1, count(db, "SELECT count(*) FROM identity.challenge WHERE id=?::uuid",
                        token.substring(0, 36)));
                assertEquals(1, mail.count());
                lab.assertRedacted(ADDRESS, token, "redaction-probe", "PSQLException", "MyBatisSystemException");
            }
            System.out.println("M7-A.5 abortedRegistrationRows=0 mailAfterRetry=1 exceptionLeaks=0");
        }
    }

    // Mailbox receipt precedes the asynchronous audit commit. Its FK check can also wait on the account.
    static void awaitDelivery(JdbcTemplate db) throws InterruptedException {
        VerificationIT.await(() -> Boolean.TRUE.equals(db.queryForObject("""
                SELECT count(*)=1 FROM identity.audit WHERE event='MAIL_DELIVERED'
                """, Boolean.class)));
    }

    static List<HttpResponse<String>> race(JdbcTemplate db, String lock,
            Callable<HttpResponse<String>> first, Callable<HttpResponse<String>> second) throws Exception {
        try (var pool = Executors.newFixedThreadPool(2);
                var holder = db.getDataSource().getConnection();
                var observer = db.getDataSource().getConnection();
                var sql = holder.createStatement(); var monitor = observer.createStatement()) {
            holder.setAutoCommit(false);
            try {
                sql.execute(lock);
                var a = pool.submit(first);
                awaitWaiters(monitor, 1);
                var b = pool.submit(second);
                awaitWaiters(monitor, 2);
                holder.commit();
                return List.of(a.get(25, TimeUnit.SECONDS), b.get(25, TimeUnit.SECONDS));
            } finally {
                holder.rollback();
            }
        }
    }

    private static void awaitWaiters(Statement monitor, int expected) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        do {
            try (var result = monitor.executeQuery("""
                    SELECT count(DISTINCT l.pid) FROM pg_locks l JOIN pg_stat_activity a USING(pid)
                    WHERE NOT l.granted AND a.usename='identity_app' AND a.datname=current_database()
                    """)) {
                result.next();
                if (result.getInt(1) == expected) return;
            }
            Thread.sleep(20);
        } while (System.nanoTime() < deadline);
        fail("Database contenders did not reach the intended lock queue");
    }

    @Test
    void auditFailureRollsBackThenCommittedResetSurvivesLostResponseAndRestart() throws Exception {
        try (var lab = new IdentityLab(); var mail = new TestMailbox()) {
            var db = lab.db();
            String before = "Initial-A8!" + UUID.randomUUID();
            String after = "Changed-B7!" + UUID.randomUUID();
            String activation;
            String reset;
            try (var app = lab.start(mail.options())) {
                check(app.post(REGISTER, EMAIL), 202, "ACCEPTED");
                activation = mail.take().token();
                check(app.post(ACTIVATE, form(activation, before)), 200, "OK");
                check(app.post(FORGOT, EMAIL), 202, "ACCEPTED");
                reset = mail.take().token();
                db.execute("""
                        CREATE FUNCTION identity.interrupt_reset() RETURNS trigger LANGUAGE plpgsql AS $$
                        BEGIN RAISE EXCEPTION 'isolated audit failure'; END;
                        $$
                        """);
                db.execute("""
                        CREATE TRIGGER interrupt_reset BEFORE INSERT ON identity.audit
                        FOR EACH ROW WHEN (NEW.event='RESET') EXECUTE FUNCTION identity.interrupt_reset()
                        """);
                check(app.post(RESET, form(reset, after)), 503, "UNAVAILABLE");
                password(db, 1, before, after);
                assertEquals(0, audits(db, "RESET"));
                assertEquals(1, count(db, """
                        SELECT count(*) FROM identity.challenge WHERE purpose='RESET' AND state='ISSUED'
                        AND attempts=0 AND consumed_at IS NULL
                        """));
                db.execute("DROP TRIGGER interrupt_reset ON identity.audit");
                db.execute("DROP FUNCTION identity.interrupt_reset()");
                loseResponse(app.port(), reset, after);
                assertCommitted(db, before, after);
            }
            try (var restarted = lab.start(mail.options())) {
                check(restarted.post(RESET, form(reset, after)), 400, "INVALID_CREDENTIAL");
                check(restarted.post(RESET, form(reset, before)), 400, "INVALID_CREDENTIAL");
                assertCommitted(db, before, after);
                assertEquals(2, mail.count());
            }
            lab.assertRedacted(ADDRESS, before, after, activation, reset);
            System.out.println("M7-A.5 rollback=1 upstream=200 downstreamBytes=0 restartReplaysDenied=2 reset=1 version=2");
        }
    }

    private static void assertCommitted(JdbcTemplate db, String before, String after) {
        password(db, 2, after, before);
        assertEquals(1, audits(db, "RESET"));
        assertEquals(0, challenges(db, "RESET", "ISSUED"));
        assertEquals(1, count(db, """
                SELECT count(*) FROM identity.challenge WHERE purpose='RESET' AND state='USED'
                AND consumed_at IS NOT NULL
                """));
    }

    // A one-request loopback proxy receives the complete upstream response, then returns no HTTP bytes.
    private static void loseResponse(int port, String token, String password) throws Exception {
        var accepted = new CompletableFuture<Boolean>();
        var proxy = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 1);
        try (var client = HttpClient.newBuilder().proxy(ProxySelector.of(null)).build()) {
            proxy.createContext(RESET, exchange -> {
                try (exchange) {
                    var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + RESET))
                            .timeout(Duration.ofSeconds(15))
                            .header("Content-Type", "application/x-www-form-urlencoded")
                            .POST(HttpRequest.BodyPublishers.ofByteArray(exchange.getRequestBody().readAllBytes()))
                            .build();
                    var result = client.send(request, HttpResponse.BodyHandlers.ofString(UTF_8));
                    accepted.complete(result.statusCode() == 200 && "OK".equals(result.body()));
                } catch (Exception failure) {
                    accepted.complete(false);
                }
            });
            proxy.start();
            try (var caller = new Socket()) {
                caller.connect(proxy.getAddress(), 5000);
                caller.setSoTimeout(20000);
                String body = "token=" + URLEncoder.encode(token, UTF_8) + "&password=" + URLEncoder.encode(password, UTF_8);
                String request = "POST " + RESET + " HTTP/1.1\r\nHost: 127.0.0.1:" + proxy.getAddress().getPort()
                        + "\r\nContent-Type: application/x-www-form-urlencoded\r\nConnection: close\r\nContent-Length: "
                        + body.length() + "\r\n\r\n" + body;
                caller.getOutputStream().write(request.getBytes(UTF_8));
                assertEquals(-1, caller.getInputStream().read());
                assertTrue(accepted.get(5, TimeUnit.SECONDS));
            }
        } finally {
            proxy.stop(0);
        }
    }

    private static Map<String, String> form(String token, String password) {
        return Map.of("token", token, "password", password);
    }

    private static void password(JdbcTemplate db, int version, String valid, String invalid) {
        assertEquals(1, count(db, "SELECT count(*) FROM identity.account WHERE status='ACTIVE' AND credential_version=?",
                version));
        String hash = db.queryForObject("SELECT password_hash FROM identity.account", String.class);
        assertTrue(PasswordPolicy.matches(valid, hash));
        assertFalse(PasswordPolicy.matches(invalid, hash));
    }

    private static int audits(JdbcTemplate db, String event) {
        return count(db, "SELECT count(*) FROM identity.audit WHERE event=?", event);
    }

    private static int challenges(JdbcTemplate db, String purpose, String state) {
        return count(db, "SELECT count(*) FROM identity.challenge WHERE purpose=? AND state=?", purpose, state);
    }

    private static int count(JdbcTemplate db, String query, Object... args) {
        return db.queryForObject(query, Integer.class, args);
    }

    private static void check(HttpResponse<String> response, int status, String body) {
        assertEquals(status, response.statusCode());
        assertTrue(body.equals(response.body()), "Unexpected response body");
    }
}
