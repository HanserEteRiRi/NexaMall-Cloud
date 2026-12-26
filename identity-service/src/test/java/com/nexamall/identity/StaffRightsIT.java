package com.nexamall.identity;

import static com.nexamall.identity.MerchantScene.M;
import static com.nexamall.identity.StaffScene.*;
import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.util.*;

import com.nimbusds.jose.util.JSONObjectUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

class StaffRightsIT {
    private static final String EMAIL = "branch.staff@example.invalid";
    private static final String SHOPS = M + "shops/";
    private static final String ROLES = M + "roles";

    @Test
    void sourcesFollowCurrentRolesAndOwnersCanInspectDisabledGrants(@TempDir Path dir) throws Exception {
        try (var s = new MerchantScene(dir)) {
            var f = new StaffScene(s);
            var staff = f.register(EMAIL);
            String local = id(s.call(s.merchant, ROLES, "local",
                    Map.of("name", "Local", "shop", f.a, "actions", List.of("VIEW", "PAUSE")), 200));
            var offer = f.invite(s.merchant, EMAIL, List.of(grant(f.a, f.reader, 1), grant(f.a, local, 1)));
            String member = id(f.accept(staff.first(), offer, "join", 200));
            String sources = SHOPS + f.a + "/sources/page/";
            String grants = SHOPS + f.a + "/staff/" + member + "/page/";
            var json = JsonMapper.builder().build();
            var roles = json.readTree(s.get(staff.first(), sources + "0", 200));
            assertEquals(2, roles.size());
            assertEquals(f.reader, roles.get(0).get("id").asString());
            assertEquals(local, roles.get(1).get("id").asString());
            assertEquals(f.a, roles.get(1).get("shop").asString());
            assertEquals(roles, json.readTree(s.get(s.readOnly, grants + "0", 200)));
            assertEquals("[]", s.get(staff.first(), sources + "1", 200));
            assertEquals("[]", s.get(s.merchant, grants + "1", 200));
            s.get(staff.first(), grants + "0", 403);
            s.get(staff.first(), SHOPS + f.c + "/sources/page/0", 404);
            assertEquals("[]", s.get(s.merchant, SHOPS + f.c + "/staff/" + member + "/page/0", 200));

            String owner = s.secondMerchant();
            f.onboard(owner);
            String other = f.open(owner, "Alpha");
            s.get(owner, grants + "0", 404);
            s.get(owner, SHOPS + other + "/staff/" + member + "/page/0", 404);

            s.call(s.merchant, ROLES + "/" + local, "disable",
                    Map.of("version", 1, "enabled", false, "actions", List.of("VIEW", "PAUSE")), 200);
            var remaining = json.readTree(s.get(staff.second(), sources + "0", 200));
            assertEquals(1, remaining.size());
            assertEquals(roles.get(0), remaining.get(0));
            var disabled = json.readTree(s.get(s.merchant, grants + "0", 200)).get(1);
            assertEquals(local, disabled.get("id").asString());
            assertEquals(2, disabled.get("version").asInt());
            assertFalse(disabled.get("enabled").asBoolean());
            String command = M + "staff/" + member + "/";
            s.call(s.merchant, command + "remove", "remove-local", grant(f.a, local, 2), 200);
            assertEquals(remaining, json.readTree(s.get(s.merchant, grants + "0", 200)));
            s.call(s.merchant, command + "remove", "remove-reader", grant(f.a, f.reader, 1), 200);
            s.get(staff.first(), sources + "0", 404);
            assertEquals("[]", s.get(s.merchant, grants + "0", 200));
            s.call(s.merchant, command + "leave", "leave", Map.of("generation", 1), 200);
            s.get(s.merchant, grants + "0", 404);
        }
    }

    @Test
    void revocationOrdersWritesAcrossReplicasAndDoesNotEndOtherRelationships(@TempDir Path dir) throws Exception {
        try (var s = new MerchantScene(dir); var buyer = new Browser()) {
            var f = new StaffScene(s);
            var staff = f.register(EMAIL);
            String buyerToken = sameMailbox(s, buyer);
            String member = joinBranches(s, f, staff);
            String b = joinOtherBusiness(s, f, staff);
            var peer = s.edge(s.instance());
            assertEquals(200, s.send(peer, staff.second(), state(f.a), null, null).statusCode());

            String local = exerciseUnion(s, f, staff, member);
            verifyOrdering(s, f, staff, peer, member, local);
            checkShop(s, f.a, 5, 5);
            checkShop(s, f.c, 3, 2);
            checkShop(s, b, 1, 0);

            s.call(s.merchant, member + "leave", "leave", Map.of("generation", 1), 200);
            for (String token : List.of(staff.first(), staff.second(),
                    s.grant(staff.one(), "merchant", true), s.grant(staff.two(), "merchant", true))) {
                visible(s, token, Set.of(b));
                assertEquals(404, s.send(peer, token, SHOPS + f.a, null, null).statusCode());
                s.get(token, state(f.c), 404);
                assertEquals(404, s.send(peer, token, state(f.a), "ordered", action("PAUSE", 3)).statusCode());
                s.call(token, state(f.c), "c-pause", action("PAUSE", 1), 404);
                assertEquals(404, s.send(peer, token, state(f.a), "after-leave", action("PAUSE", 5)).statusCode());
            }
            s.call(staff.first(), state(b), "b-pause", action("PAUSE", 1), 200);
            assertEquals(200, s.send(peer, staff.second(), state(b), "b-resume", action("RESUME", 2)).statusCode());
            assertEquals(200, buyer.resource(s.identity, "buyer", buyerToken));
            checkShop(s, f.a, 5, 5);
            checkShop(s, f.c, 3, 2);
            checkShop(s, b, 3, 2);
            assertEquals(1, s.lab.db().queryForObject(
                    "SELECT count(*) FROM merchant.shop_grant WHERE revoked_at IS NULL AND shop_id=?::uuid",
                    Integer.class, b));
            assertEquals(0, s.lab.db().queryForObject(
                    "SELECT count(*) FROM merchant.shop_grant WHERE revoked_at IS NULL AND shop_id<>?::uuid",
                    Integer.class, b));
            System.out.println("M7-E rights devices=2 renewed=2 writeFirst=200/200 revokeFirst=200/403"
                    + " deniedReplaysAfterLeave=8 shopAuditsA=4 shopAuditsC=2 shopAuditsB=2 roleProofs=9 buyer=200");
        }
    }

    private static String sameMailbox(MerchantScene s, Browser buyer) throws Exception {
        assertEquals(202, s.identity.post("/buyer/register", Map.of("email", EMAIL)).statusCode());
        String token = s.mail.take().token();
        String password = Login.random();
        s.redact(token, password);
        assertEquals(200, s.identity.post("/buyer/activate", Map.of("token", token, "password", password)).statusCode());
        assertEquals(200, buyer.post(s.identity, "/auth/buyer/password",
                Map.of("email", EMAIL, "password", password)).statusCode());
        String access = s.grant(buyer, "buyer", false);
        assertEquals(200, buyer.resource(s.identity, "buyer", access));
        s.get(access, SHOPS + "page/0", 403);
        return access;
    }

    private static String joinBranches(MerchantScene s, StaffScene f, Staff staff) throws Exception {
        var first = f.invite(s.merchant, EMAIL, List.of(grant(f.a, f.reader, 1)));
        String member = id(f.accept(staff.first(), first, "join-a", 200));
        for (String token : List.of(staff.first(), staff.second())) {
            visible(s, token, Set.of(f.a));
            assertEquals(List.of("VIEW"), JSONObjectUtils.parse(s.get(token, SHOPS + f.a, 200)).get("actions"));
            s.call(token, state(f.a), "read-only", action("PAUSE", 1), 403);
            s.get(token, SHOPS + f.c, 404);
            s.call(token, state(f.c), "hidden", action("PAUSE", 1), 404);
        }
        var next = f.invite(s.merchant, EMAIL, List.of(grant(f.c, f.reader, 1)));
        assertEquals(member, id(f.accept(staff.second(), next, "join-c", 200)));
        for (String token : List.of(staff.first(), staff.second())) {
            visible(s, token, Set.of(f.a, f.c));
            assertEquals(f.c, id(s.get(token, SHOPS + f.c, 200)));
        }
        return M + "staff/" + member + "/";
    }

    private static String joinOtherBusiness(MerchantScene s, StaffScene f, Staff staff) throws Exception {
        String owner = s.secondMerchant();
        f.onboard(owner);
        String b = f.open(owner, "Alpha");
        s.get(staff.first(), SHOPS + b, 404);
        String operator = f.templates(owner).get("OPERATOR");
        var offer = f.invite(owner, EMAIL, List.of(grant(b, operator, 1)));
        f.accept(staff.second(), offer, "join-b", 200);
        var aDetail = JSONObjectUtils.parse(s.get(staff.first(), SHOPS + f.a, 200));
        var bDetail = JSONObjectUtils.parse(s.get(staff.first(), SHOPS + b, 200));
        assertEquals(aDetail.get("name"), bDetail.get("name"));
        assertNotEquals(aDetail.get("business"), bDetail.get("business"));
        assertEquals("STAFF", bDetail.get("relationship"));
        visible(s, staff.second(), Set.of(f.a, f.c, b));
        return b;
    }

    private static String exerciseUnion(MerchantScene s, StaffScene f, Staff staff, String member) throws Exception {
        String shared = id(s.call(s.merchant, ROLES, "shared", Map.of("name", "Shared", "template", f.operator), 200));
        String local = id(s.call(s.merchant, ROLES, "local",
                Map.of("name", "Local", "shop", f.a, "actions", List.of("VIEW", "PAUSE")), 200));
        s.call(s.merchant, member + "grant", "shared-a", grant(f.a, shared, 1), 200);
        s.call(s.merchant, member + "grant", "shared-c", grant(f.c, shared, 1), 200);
        s.call(s.merchant, member + "grant", "local-a", grant(f.a, local, 1), 200);
        s.call(staff.first(), state(f.a), "union", action("PAUSE", 1), 200);
        s.call(staff.second(), state(f.a), "union", action("PAUSE", 1), 200);
        s.call(staff.second(), state(f.a), "resume", action("RESUME", 2), 200);
        s.call(staff.second(), state(f.c), "c-pause", action("PAUSE", 1), 200);
        s.call(staff.first(), state(f.c), "c-resume", action("RESUME", 2), 200);
        checkShop(s, f.a, 3, 3);
        checkShop(s, f.c, 3, 2);
        s.call(s.merchant, ROLES + "/" + shared, "reduce",
                Map.of("version", 1, "enabled", true, "actions", List.of("VIEW", "RESUME")), 200);
        for (String token : List.of(staff.first(), staff.second())) {
            s.call(token, state(f.c), "c-pause", action("PAUSE", 1), 403);
            s.call(token, state(f.c), "c-denied", action("PAUSE", 3), 403);
            assertEquals(List.of("PAUSE", "RESUME", "VIEW"),
                    JSONObjectUtils.parse(s.get(token, SHOPS + f.a, 200)).get("actions"));
        }
        return local;
    }

    private static void verifyOrdering(MerchantScene s, StaffScene f, Staff staff, EdgeChild peer,
                                       String member, String local) throws Exception {
        var target = grant(f.a, local, 1);
        String remove = member + "remove";
        String a = state(f.a);
        assertEquals(List.of(200, 200), StaffQueue.race(s, f.a,
                () -> s.send(s.gateway, staff.first(), a, "ordered", action("PAUSE", 3)).statusCode(),
                () -> s.send(peer, s.merchant, remove, "remove-second", target).statusCode()));
        assertEquals("PAUSED", JSONObjectUtils.parse(s.get(staff.second(), a, 200)).get("intent"));
        s.call(staff.second(), a, "ordered", action("PAUSE", 3), 403);
        s.call(staff.second(), a, "resume-again", action("RESUME", 4), 200);
        checkShop(s, f.a, 5, 5);

        s.call(s.merchant, member + "grant", "regrant", target, 200);
        assertEquals(List.of(200, 403), StaffQueue.race(s, f.a,
                () -> s.send(s.gateway, s.merchant, remove, "remove-first", target).statusCode(),
                () -> s.send(peer, staff.second(), a, "blocked", action("PAUSE", 5)).statusCode()));
        for (String token : List.of(staff.first(), staff.second())) {
            assertEquals(List.of("RESUME", "VIEW"), JSONObjectUtils.parse(s.get(token, SHOPS + f.a, 200)).get("actions"));
            s.call(token, a, "ordered", action("PAUSE", 3), 403);
            s.call(token, a, "blocked", action("PAUSE", 5), 403);
        }
        assertEquals(List.of(1, 1, 1, 1, 2), s.lab.db().queryForList("""
                SELECT a.version FROM merchant.staff_audit a JOIN merchant.shop_audit h USING(request_id,shop_id)
                WHERE a.shop_id=?::uuid ORDER BY h.version
                """, Integer.class, f.a));
    }

    private static String state(String shop) {
        return SHOPS + shop + "/state";
    }

    private static Map<String,Object> action(String action, int version) {
        return Map.of("action", action, "version", version, "reason", "SYNTHETIC-shift");
    }

    private static void visible(MerchantScene s, String token, Set<String> expected) throws Exception {
        var shops = JsonMapper.builder().build().readTree(s.get(token, SHOPS + "page/0", 200));
        var actual = new HashSet<String>();
        for (var shop : shops) assertTrue(actual.add(shop.get("id").asString()));
        assertEquals(expected, actual);
    }

    private static void checkShop(MerchantScene s, String shop, int version, int proofs) {
        var db = s.lab.db();
        assertEquals(version, db.queryForObject("""
                SELECT version FROM merchant.shop WHERE id=?::uuid AND intent='OPEN' AND restriction='NONE' AND NOT closed
                """, Integer.class, shop));
        assertEquals(version - 1, db.queryForObject(
                "SELECT count(*) FROM merchant.shop_audit WHERE shop_id=?::uuid", Integer.class, shop));
        assertEquals(proofs, db.queryForObject("""
                SELECT count(*) FROM merchant.staff_audit a JOIN merchant.shop_audit h
                USING(request_id,shop_id,actor,action) JOIN merchant.employment e ON e.id=a.employment_id
                WHERE a.shop_id=?::uuid AND a.actor=e.subject AND a.result='APPLIED' AND a.action IN ('PAUSE','RESUME')
                """, Integer.class, shop));
    }
}
