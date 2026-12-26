package com.nexamall.identity;

import static com.nexamall.identity.MerchantScene.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import java.net.Socket;
import java.nio.file.Path;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import com.nimbusds.jose.util.JSONObjectUtils;
import com.nimbusds.jwt.SignedJWT;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;

class ReviewRaceIT {
    private static final String REASON = "SYNTHETIC-fix-contact";

    @Test
    void oppositeDecisionsQueueOnBothVersionsAndLostApprovalSurvivesRestart(@TempDir Path dir) throws Exception {
        try (var s = new MerchantScene(dir)) {
            s.authorize(s.reviewer);
            String other = s.inviteReviewer();
            var peer = s.edge(s.instance());
            approveAfterCorrection(s, peer, other);
            new MerchantJourney(s).run(peer);
        }
    }

    static void approveAfterCorrection(MerchantScene s, EdgeChild peer, String other) throws Exception {
        var db = s.lab.db();
        String proof = (String) JSONObjectUtils.parse(
                s.call(s.merchant, M + "materials", "proof", material("digital"), 200)).get("id");
        UUID one = submit(s, proof, 1);
        // Warm up both TLS, JWT, online session and decision paths before holding the application row.
        s.call(s.reviewer, path(one), "warm", vote(2, true), 409);
        assertEquals(409, s.send(peer, other, path(one), "warm", vote(2, false)).statusCode());
        race(s, peer, other, one, 1);
        verifyDecision(db, one, other, 1, "REJECTED");
        assertTrue(s.get(s.merchant, M + "applications/" + one, 200).contains(REASON));
        assertTrue(s.get(s.merchant, M + "notifications/page/0", 200).contains(REASON));
        counts(db, 1, 0);

        UUID two = submit(s, proof, 2);
        assertNotEquals(one, two);
        s.call(s.reviewer, path(one), "stale", vote(1, true), 409);
        s.call(s.reviewer, path(two), "wrong-version", vote(1, true), 409);
        race(s, peer, other, two, 2);
        verifyDecision(db, two, s.reviewer, 2, "APPROVED");
        counts(db, 2, 1);
        String reply = db.queryForObject("""
                SELECT reply FROM merchant.command WHERE domain='PLATFORM' AND command_key='approve-2'
                """, String.class);
        s.restartMerchant();
        assertTrue(s.call(s.reviewer, path(two), "approve-2", vote(2, true), 200).equals(reply));
        s.call(s.reviewer, path(two), "approve-2", vote(2, false), 409);
        String inbox = s.get(s.merchant, M + "notifications/page/0", 200);
        assertTrue(inbox.contains(REASON) && inbox.contains("APPROVED"));
        counts(db, 2, 1);
        verifyDecision(db, one, other, 1, "REJECTED");
        verifyDecision(db, two, s.reviewer, 2, "APPROVED");
        System.out.println("M7-D review processes=2 reviewers=2 waiters=2+2 winners=REJECTED,APPROVED"
                + " conflicts=2 unreadResponses=1 restarts=1 decisions=2 notifications=2 businesses=1"
                + " proprietors=1 entitlements=1");
    }

    private static UUID submit(MerchantScene s, String proof, int version) throws Exception {
        var body = Map.of("legalName", "SYNTHETIC-Digital", "contact", "SYNTHETIC-contact-" + version,
                "categories", List.of("DIGITAL"), "materials", List.of(proof));
        var result = JSONObjectUtils.parse(s.call(s.merchant, M + "applications", "submit-" + version, body, 200));
        assertEquals(version, ((Number) result.get("version")).intValue());
        assertEquals("PENDING", result.get("status"));
        return UUID.fromString((String) result.get("id"));
    }

    private static String path(UUID id) {
        return P + "applications/" + id + "/decision";
    }

    private static Map<String, Object> vote(int version, boolean approve) {
        return Map.of("version", version, "decision", approve ? "APPROVED" : "REJECTED",
                "reason", approve ? "" : REASON);
    }

    private static void race(MerchantScene s, EdgeChild peer, String other, UUID id, int version) throws Exception {
        var source = s.lab.db().getDataSource();
        String path = path(id);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor();
                var holder = source.getConnection(); var observer = source.getConnection();
                var lock = holder.prepareStatement("SELECT id FROM merchant.application WHERE id=? FOR UPDATE");
                var monitor = observer.createStatement();
                var socket = version == 2 ? new Socket("127.0.0.1", s.gateway.port()) : null) {
            holder.setAutoCommit(false);
            try {
                lock.setObject(1, id);
                try (var rows = lock.executeQuery()) {
                    assertTrue(rows.next());
                }
                Callable<Integer> rejection = () ->
                        s.send(peer, other, path, "reject-" + version, vote(version, false)).statusCode();
                if (version == 1) {
                    var first = pool.submit(rejection);
                    awaitWaiters(monitor, 1);
                    var second = pool.submit(() -> s.send(s.gateway, s.reviewer, path, "approve-1", vote(1, true)));
                    awaitWaiters(monitor, 2);
                    holder.commit();
                    assertEquals(200, first.get());
                    assertEquals(409, second.get().statusCode());
                } else {
                    // Send a full request but never read a single response byte, even after the commit.
                    String body = JSONObjectUtils.toJSONString(vote(2, true));
                    String request = "POST " + path + " HTTP/1.1\r\nHost: 127.0.0.1:" + s.gateway.port()
                            + "\r\nAuthorization: Bearer " + s.reviewer + "\r\nIdempotency-Key: approve-2"
                            + "\r\nContent-Type: application/json\r\nContent-Length: " + body.getBytes(UTF_8).length
                            + "\r\nConnection: close\r\n\r\n" + body;
                    socket.getOutputStream().write(request.getBytes(UTF_8));
                    awaitWaiters(monitor, 1);
                    var second = pool.submit(rejection);
                    awaitWaiters(monitor, 2);
                    holder.commit();
                    assertEquals(409, second.get());
                    verifyDecision(s.lab.db(), id, s.reviewer, 2, "APPROVED");
                }
            } finally {
                holder.rollback();
            }
        }
    }

    static void awaitWaiters(Statement monitor, int expected) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        do {
            try (var rows = monitor.executeQuery("""
                    SELECT count(DISTINCT l.pid) FROM pg_locks l JOIN pg_stat_activity a USING(pid)
                    WHERE NOT l.granted AND a.usename='merchant_app' AND a.datname=current_database()
                    """)) {
                rows.next();
                if (rows.getInt(1) == expected) return;
            }
            Thread.sleep(10);
        } while (System.nanoTime() < deadline);
        fail("Missing concurrent merchant lock waiters, expected " + expected);
    }

    private static void verifyDecision(JdbcTemplate db, UUID id, String token, int version, String result)
            throws Exception {
        UUID reviewer = UUID.fromString(SignedJWT.parse(token).getJWTClaimsSet().getSubject());
        assertEquals(1, db.queryForObject("""
                SELECT count(*) FROM merchant.decision d
                JOIN merchant.application a ON a.id=d.application AND a.version=d.version AND a.status=d.decision
                JOIN merchant.notification n ON n.application=a.id AND n.recipient=a.applicant
                WHERE a.id=? AND d.reviewer=? AND d.version=? AND d.decision=? AND d.request_id IS NOT NULL
                  AND d.reason=a.reason AND d.reason=? AND d.decided_at>=a.submitted_at
                """, Integer.class, id, reviewer, version, result, version == 1 ? REASON : ""));
    }

    private static void counts(JdbcTemplate db, int versions, int businesses) {
        for (String table : List.of("application", "decision", "notification")) {
            assertEquals(versions, db.queryForObject("SELECT count(*) FROM merchant." + table, Integer.class), table);
        }
        for (String table : List.of("business", "proprietor", "entitlement")) {
            assertEquals(businesses, db.queryForObject("SELECT count(*) FROM merchant." + table, Integer.class), table);
        }
        assertEquals(businesses, db.queryForObject("""
                SELECT count(*) FROM merchant.proprietor p JOIN merchant.entitlement e USING(business_id)
                JOIN merchant.application a ON a.id=e.application AND a.applicant=p.subject AND a.status='APPROVED'
                WHERE e.code='DIGITAL'
                """, Integer.class));
    }
}
