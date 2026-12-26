package com.nexamall.identity;

import static com.nexamall.identity.MerchantScene.M;
import static com.nexamall.identity.StaffScene.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import java.net.Socket;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.TimeUnit;

import com.nimbusds.jose.util.JSONObjectUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class StaffRaceIT {
    private static final String FIRST = "delegate@example.invalid";
    private static final String NEXT = "candidate@example.invalid";

    @Test
    void durableAcceptanceAndCompetingChangesUseOneBusinessOrder(@TempDir Path dir) throws Exception {
        try (var s = new MerchantScene(dir)) {
            var f = new StaffScene(s);
            var staff = f.register(FIRST);
            var reader = f.invite(s.merchant, FIRST, List.of(grant(f.c, f.reader, 1)));
            String member = recover(s, f, staff, reader);
            var peer = s.edge(s.instance());
            var admin = f.invite(s.merchant, FIRST, List.of(grant(f.a, f.admin, 1)));
            assertEquals(200, s.send(peer, staff.second(), M + "shops/" + f.c, null, null).statusCode());
            f.accept(staff.first(), admin, "lost", 409);
            assertEquals(List.of(200, 409), StaffQueue.race(s, f.a,
                    () -> s.send(s.gateway, staff.first(), admin.path(), "win", admin.body()).statusCode(),
                    () -> s.send(peer, staff.second(), admin.path(), "lose", admin.body()).statusCode()));
            var replay = s.send(peer, staff.second(), admin.path(), "win", admin.body());
            assertEquals(200, replay.statusCode());
            assertEquals(member, id(replay.body()));
            var next = f.register(NEXT);
            compete(s, f, peer, staff, member, next);
            verify(s, member);
            System.out.println("M7-E races queuedPairs=5 accept=200/409 cancel=200/409 resend=200/404"
                    + " edit=200/409 remove=200/404 outage=503 rollback=503 unread=1 restarts=2"
                    + " staffAccounts=2 tenures=1 invitations=6 accepted=2 grants=2 activeGrants=1");
        }
    }

    private static String recover(MerchantScene s, StaffScene f, Staff staff, Invitation offer) throws Exception {
        var db = s.lab.db();
        s.identity.close();
        f.accept(staff.first(), offer, "lost", 503);
        unchanged(s);
        s.restartIdentity();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(18);
        while (s.send(s.gateway, s.merchant, M + "shops/" + f.c, null, null).statusCode() == 503) {
            assertTrue(System.nanoTime() < deadline, "Identity channel did not reconnect");
            Thread.sleep(200);
        }
        s.get(s.merchant, M + "shops/" + f.c, 200);
        db.execute("REVOKE INSERT ON merchant.staff_audit FROM merchant_app");
        try {
            f.accept(staff.first(), offer, "lost", 503);
            unchanged(s);
        } finally {
            db.execute("GRANT INSERT ON merchant.staff_audit TO merchant_app");
        }
        String body = JSONObjectUtils.toJSONString(new HashMap<>(offer.body()));
        String request = "POST " + offer.path() + " HTTP/1.1\r\nHost: 127.0.0.1:" + s.gateway.port()
                + "\r\nAuthorization: Bearer " + staff.first() + "\r\nIdempotency-Key: lost"
                + "\r\nContent-Type: application/json\r\nContent-Length: " + body.getBytes(UTF_8).length
                + "\r\nConnection: close\r\n\r\n" + body;
        try (var socket = new Socket("127.0.0.1", s.gateway.port())) {
            socket.getOutputStream().write(request.getBytes(UTF_8));
            deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
            while (db.queryForObject("SELECT count(*) FROM merchant.invitation WHERE status='ACCEPTED'",
                    Integer.class) == 0) {
                assertTrue(System.nanoTime() < deadline, "Missing commit before restart");
                Thread.sleep(25);
            }
        }
        s.restartMerchant();
        String member = id(f.accept(staff.first(), offer, "lost", 200));
        assertEquals(member, db.queryForObject("SELECT accepted_by::text FROM merchant.invitation", String.class));
        return member;
    }

    private static void unchanged(MerchantScene s) {
        var db = s.lab.db();
        assertEquals(1, db.queryForObject("""
                SELECT count(*) FROM merchant.invitation WHERE status='PENDING' AND version=1 AND accepted_by IS NULL
                """, Integer.class));
        for (String table : List.of("employment", "shop_grant", "staff_audit WHERE action IN ('ACCEPT','GRANT')",
                "command WHERE command_key='lost'")) {
            assertEquals(0, db.queryForObject("SELECT count(*) FROM merchant." + table, Integer.class));
        }
    }

    private static void compete(MerchantScene s, StaffScene f, EdgeChild peer, Staff sender,
                                String member, Staff next) throws Exception {
        var read = List.of(grant(f.a, f.reader, 1));
        for (String action : List.of("cancel", "resend")) {
            var offer = f.invite(s.merchant, NEXT, read);
            String path = M + "invitations/" + offer.id() + "/" + action;
            assertEquals(List.of(200, action.equals("cancel") ? 409 : 404), StaffQueue.race(s, f.a,
                    () -> s.send(s.gateway, s.merchant, path, action, Map.of("version", 1)).statusCode(),
                    () -> s.send(peer, next.first(), offer.path(), "later", offer.body()).statusCode()));
            if (action.equals("resend")) {
                var newMail = f.delivered(NEXT, s.call(s.merchant, path, action, Map.of("version", 1), 200), 2);
                assertFalse(newMail.token().equals(offer.token()));
            }
        }
        String role = id(s.call(s.merchant, M + "roles", "role",
                Map.of("name", "Shift", "actions", List.of("VIEW")), 200));
        var stale = f.invite(s.merchant, NEXT, List.of(grant(f.a, role, 1), grant(f.c, f.reader, 1)));
        var update = Map.of("actions", List.of("VIEW", "PAUSE"), "enabled", true, "version", 1);
        assertEquals(List.of(200, 409), StaffQueue.race(s, f.a,
                () -> s.send(s.gateway, s.merchant, M + "roles/" + role, "edit", update).statusCode(),
                () -> s.send(peer, next.first(), stale.path(), "stale", stale.body()).statusCode()));
        assertEquals(List.of(1, 2), s.lab.db().queryForList("""
                SELECT version FROM merchant.role_revision WHERE role_id=?::uuid ORDER BY version
                """, Integer.class, role));
        var delegated = f.invite(sender.first(), NEXT, read);
        assertEquals(List.of(200, 404), StaffQueue.race(s, f.a,
                () -> s.send(s.gateway, s.merchant, M + "staff/" + member + "/remove", "remove",
                        grant(f.a, f.admin, 1)).statusCode(),
                () -> s.send(peer, next.second(), delegated.path(), "removed", delegated.body()).statusCode()));
        s.get(next.first(), M + "shops/" + f.a, 404);
        s.get(next.second(), M + "shops/" + f.c, 404);
    }

    private static void verify(MerchantScene s, String member) {
        var db = s.lab.db();
        assertEquals(2, s.accounts.db().queryForObject("""
                SELECT count(*) FROM identity.account WHERE domain='MERCHANT' AND delivery_email IN (?,?)
                AND status='ACTIVE' AND credential_version=1 AND verified_at IS NOT NULL
                """, Integer.class, FIRST, NEXT));
        assertEquals(List.of(member), db.queryForList("SELECT id::text FROM merchant.employment", String.class));
        assertEquals(List.of("ACCEPTED2", "ACCEPTED2", "PENDING1", "PENDING1", "PENDING2", "REVOKED2"),
                db.queryForList("SELECT status||version FROM merchant.invitation ORDER BY 1", String.class));
        assertEquals(List.of("lost", "win"), db.queryForList("""
                SELECT command_key FROM merchant.command WHERE operation='accept' ORDER BY 1
                """, String.class));
        assertEquals(List.of(false, true), db.queryForList("""
                SELECT g.revoked_at IS NULL FROM merchant.shop_grant g JOIN merchant.invitation i
                ON i.id=g.invitation_id AND i.accepted_by=g.employment_id JOIN merchant.staff_audit a
                ON a.invitation_id=i.id AND a.employment_id=i.accepted_by AND a.action='GRANT'
                AND a.shop_id=g.shop_id AND a.role_id=g.role_id AND a.version=g.granted_version
                JOIN merchant.staff_audit b ON b.request_id=a.request_id AND b.action='ACCEPT'
                AND b.invitation_id=i.id AND b.version=i.version
                WHERE i.accepted_by=?::uuid AND g.granted_version=1 ORDER BY 1
                """, Boolean.class, member));
        assertEquals(5, db.queryForObject("""
                SELECT count(*) FROM merchant.staff_audit WHERE action IN ('GRANT','ACCEPT','REMOVE')
                """, Integer.class));
    }
}
