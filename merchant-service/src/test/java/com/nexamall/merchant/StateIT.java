package com.nexamall.merchant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import tools.jackson.databind.JsonNode;

class StateIT {
    private static void denied(int status, Executable action) {
        assertThat(assertThrows(Rejected.class, action).status).isEqualTo(status);
    }

    private static void onboard(BusinessLab lab, Actor actor, String name) {
        String id = lab.apply(actor, "submit", name, lab.upload(actor, "proof"), "DIGITAL");
        lab.call(lab.reviewer, "/api/platform/applications/" + id + "/decision", id,
                Map.of("version", 1, "decision", "APPROVED", "reason", ""));
    }

    private static String open(BusinessLab lab, Actor actor, String name) {
        String reply = lab.call(actor, "/api/merchant/shops", name,
                Map.of("name", name, "categories", List.of("DIGITAL")));
        return UUID.fromString((String) MerchantService.JSON.readValue(reply, Map.class).get("id")).toString();
    }

    private static String path(Actor actor, String shop) {
        return (actor.domain().equals("MERCHANT") ? "/api/merchant/" : "/api/platform/") + "shops/" + shop + "/state";
    }

    private static JsonNode state(BusinessLab lab, Actor actor, String shop) {
        return MerchantService.JSON.readTree(lab.call(actor, path(actor, shop), "", null));
    }

    private static String change(BusinessLab lab, Actor actor, String shop, int version, String action, String key) {
        return lab.call(actor, path(actor, shop), key, Map.of("version", version, "action", action, "reason", "Test " + key));
    }

    private static void rules(JsonNode view, int version, String intent, String restriction, boolean closed,
            boolean create, boolean pay, boolean ship, boolean refundUnshipped) {
        assertThat(view.get("version").asInt()).isEqualTo(version);
        assertThat(view.get("intent").asString()).isEqualTo(intent);
        assertThat(view.get("restriction").asString()).isEqualTo(restriction);
        String reason = closed ? "CLOSED" : restriction.equals("NONE") ? intent : restriction;
        assertThat(view.get("reason").asString()).isEqualTo(reason);
        var expected = Map.of("closed", closed, "publish", create, "newOrders", create, "pay", pay,
                "ship", ship, "refundUnshipped", refundUnshipped, "history", true, "refund", true, "support", true);
        expected.forEach((key, value) -> assertThat(view.get(key).asBoolean()).as(key).isEqualTo(value));
    }

    @Test
    void restrictionsOverrideIntentWithoutAffectingSiblingOrForeignShops() throws Exception {
        try (var lab = new BusinessLab()) {
            var owner = lab.owner;
            var platform = lab.reviewer;
            onboard(lab, owner, "Example A");
            onboard(lab, lab.other, "Example B");
            String a = open(lab, owner, "Alpha");
            String c = open(lab, owner, "Charlie");
            String b = open(lab, lab.other, "Bravo");
            denied(404, () -> state(lab, lab.other, a));
            denied(404, () -> change(lab, lab.other, a, 1, "PAUSE", "foreign"));
            denied(403, () -> change(lab, platform, a, 1, "PAUSE", "wrong"));
            denied(403, () -> change(lab, owner, a, 1, "FREEZE_RISK", "wrong"));
            denied(400, () -> lab.call(owner, path(owner, a), "blank",
                    Map.of("version", 1, "action", "PAUSE", "reason", " ")));
            lab.db.execute("REVOKE INSERT ON merchant.shop_audit FROM merchant_app");
            assertThrows(org.springframework.dao.DataAccessException.class,
                    () -> change(lab, owner, a, 1, "PAUSE", "pause"));
            rules(state(lab, owner, a), 1, "OPEN", "NONE", false, true, true, true, false);
            assertThat(lab.db.queryForList("SELECT version FROM merchant.shop_audit")).isEmpty();
            lab.db.execute("GRANT INSERT ON merchant.shop_audit TO merchant_app");
            String paused = change(lab, owner, a, 1, "PAUSE", "pause");
            rules(MerchantService.JSON.readTree(paused), 2, "PAUSED", "NONE", false, false, true, true, false);
            denied(409, () -> change(lab, owner, a, 2, "PAUSE", "again"));
            denied(409, () -> change(lab, platform, a, 1, "FREEZE_RISK", "stale"));
            change(lab, platform, a, 2, "FREEZE_BUSINESS", "business");
            rules(state(lab, owner, a), 3, "PAUSED", "BUSINESS", false, false, false, true, false);
            denied(403, () -> change(lab, owner, a, 3, "UNFREEZE", "bypass"));
            change(lab, platform, a, 3, "UNFREEZE", "lift");
            rules(state(lab, owner, a), 4, "PAUSED", "NONE", false, false, true, true, false);
            change(lab, platform, a, 4, "FREEZE_RISK", "risk");
            change(lab, owner, a, 5, "RESUME", "resume");
            assertThat(change(lab, owner, a, 1, "PAUSE", "pause")).isEqualTo(paused);
            rules(state(lab, owner, a), 6, "OPEN", "RISK", false, false, false, false, true);
            rules(state(lab, owner, c), 1, "OPEN", "NONE", false, true, true, true, false);
            rules(state(lab, lab.other, b), 1, "OPEN", "NONE", false, true, true, true, false);
            change(lab, platform, a, 6, "UNFREEZE", "clear");
            rules(state(lab, platform, a), 7, "OPEN", "NONE", false, true, true, true, false);
            denied(409, () -> change(lab, owner, a, 7, "CLOSE", "unknown"));
            assertThat(lab.db.queryForList("""
                    SELECT version || '/' || domain || '/' || actor || '/' || action || '/' || reason
                    FROM merchant.shop_audit WHERE shop_id=? AND occurred_at IS NOT NULL AND request_id IS NOT NULL
                    ORDER BY version
                    """, String.class, UUID.fromString(a))).containsExactly(
                    "2/MERCHANT/" + owner.id() + "/PAUSE/Test pause",
                    "3/PLATFORM/" + platform.id() + "/FREEZE_BUSINESS/Test business",
                    "4/PLATFORM/" + platform.id() + "/UNFREEZE/Test lift",
                    "5/PLATFORM/" + platform.id() + "/FREEZE_RISK/Test risk",
                    "6/MERCHANT/" + owner.id() + "/RESUME/Test resume",
                    "7/PLATFORM/" + platform.id() + "/UNFREEZE/Test clear");
            assertThat(lab.db.queryForObject("SELECT count(DISTINCT request_id) FROM merchant.shop_audit",
                    Integer.class)).isEqualTo(6);
        }
    }

    private static int race(CyclicBarrier ready, BusinessLab lab, Actor actor, String shop, String action)
            throws Exception {
        ready.await(5, TimeUnit.SECONDS);
        try {
            change(lab, actor, shop, 1, action, action);
            return 200;
        } catch (Rejected rejected) {
            return rejected.status;
        }
    }

    @Test
    void competingOwnerAndPlatformCommandsRequireRetryAtTheWinningVersion() throws Exception {
        try (var lab = new BusinessLab(); var pool = Executors.newFixedThreadPool(2)) {
            onboard(lab, lab.owner, "Example A");
            String shop = open(lab, lab.owner, "Alpha");
            var ready = new CyclicBarrier(2);
            var pause = pool.submit(() -> race(ready, lab, lab.owner, shop, "PAUSE"));
            var freeze = pool.submit(() -> race(ready, lab, lab.reviewer, shop, "FREEZE_BUSINESS"));
            int ownerResult = pause.get(10, TimeUnit.SECONDS);
            assertThat(List.of(ownerResult, freeze.get(10, TimeUnit.SECONDS))).containsExactlyInAnyOrder(200, 409);
            if (ownerResult == 200) {
                change(lab, lab.reviewer, shop, 2, "FREEZE_BUSINESS", "retry");
            } else {
                change(lab, lab.owner, shop, 2, "PAUSE", "retry");
            }
            rules(state(lab, lab.owner, shop), 3, "PAUSED", "BUSINESS", false, false, false, true, false);
            assertThat(lab.db.queryForList("SELECT action FROM merchant.shop_audit", String.class))
                    .containsExactlyInAnyOrder("PAUSE", "FREEZE_BUSINESS");
        }
    }

    @Test
    void onlyVerifiedZeroBalancesPermitAnIrreversibleClose() throws Exception {
        var balance = new AtomicReference<Clearance.Balance>();
        var checked = new AtomicReference<String>();
        try (var lab = new BusinessLab(id -> {
            checked.set(id);
            var snapshot = balance.get();
            if (snapshot == null) Thread.sleep(1500);
            return snapshot == null ? new Clearance.Balance(0, 0, 0) : snapshot;
        })) {
            var owner = lab.owner;
            onboard(lab, owner, "Example A");
            String shop = open(lab, owner, "Alpha");
            denied(400, () -> lab.call(owner, path(owner, shop), "spoof",
                    Map.of("version", 1, "action", "CLOSE", "reason", "Test", "orders", 0, "refunds", 0, "settlements", 0)));
            assertThat(checked.get()).isNull();
            denied(409, () -> change(lab, owner, shop, 1, "CLOSE", "timeout"));
            assertThat(checked.get()).isEqualTo(shop);
            for (var pending : List.of(new Clearance.Balance(1, 0, 0), new Clearance.Balance(0, 1, 0),
                    new Clearance.Balance(0, 0, 1))) {
                balance.set(pending);
                denied(409, () -> change(lab, owner, shop, 1, "CLOSE", "close"));
            }
            assertThat(lab.db.queryForList("SELECT version FROM merchant.shop_audit")).isEmpty();
            rules(state(lab, owner, shop), 1, "OPEN", "NONE", false, true, true, true, false);
            balance.set(new Clearance.Balance(0, 0, 0));
            String reply = change(lab, owner, shop, 1, "CLOSE", "close");
            assertThat(change(lab, owner, shop, 1, "CLOSE", "close")).isEqualTo(reply);
            denied(409, () -> change(lab, owner, shop, 2, "RESUME", "reopen"));
            denied(409, () -> change(lab, lab.reviewer, shop, 2, "FREEZE_RISK", "late"));
            assertThrows(org.springframework.dao.DataIntegrityViolationException.class,
                    () -> lab.db.update("UPDATE merchant.shop SET closed=false,version=version+1 WHERE id=?",
                            UUID.fromString(shop)));
            rules(state(lab, owner, shop), 2, "OPEN", "NONE", true, false, false, false, false);
            assertThat(lab.db.queryForList("SELECT action FROM merchant.shop_audit", String.class)).containsExactly("CLOSE");
        }
    }

    @Test
    void settledClosureEndsRiskInstructionsButRetainsAuditAndAftercare() throws Exception {
        try (var lab = new BusinessLab(shop -> new Clearance.Balance(0, 0, 0))) {
            onboard(lab, lab.owner, "Example owner");
            for (String prior : List.of("NONE", "BUSINESS", "RISK")) {
                String shop = open(lab, lab.owner, prior);
                boolean restricted = !prior.equals("NONE");
                boolean risk = prior.equals("RISK");
                int version = restricted ? 2 : 1;
                if (restricted) change(lab, lab.reviewer, shop, 1, "FREEZE_" + prior, "freeze-" + prior);
                rules(state(lab, lab.owner, shop), version, "OPEN", prior, false,
                        !restricted, !restricted, !risk, risk);

                String key = "close-" + prior;
                String closed = change(lab, lab.owner, shop, version, "CLOSE", key);
                assertThat(change(lab, lab.owner, shop, version, "CLOSE", key)).isEqualTo(closed);
                var expected = MerchantService.JSON.readTree(closed);
                rules(expected, version + 1, "OPEN", prior, true, false, false, false, false);
                for (Actor reader : List.of(lab.owner, lab.reviewer)) {
                    assertThat(state(lab, reader, shop)).isEqualTo(expected);
                }
                var actions = lab.db.queryForList(
                        "SELECT action FROM merchant.shop_audit WHERE shop_id=? ORDER BY version",
                        String.class, UUID.fromString(shop));
                assertThat(actions).isEqualTo(restricted ? List.of("FREEZE_" + prior, "CLOSE") : List.of("CLOSE"));
            }
            System.out.println("M7-D settled closures=3 dualReads=6 replays=3 auditRows=5 riskBefore=1 riskAfter=0");
        }
    }
}
