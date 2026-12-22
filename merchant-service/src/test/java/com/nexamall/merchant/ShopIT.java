package com.nexamall.merchant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.sql.Connection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

class ShopIT {
    private static final String SHOPS = "/api/merchant/shops";

    private static void denied(int status, Executable action) {
        assertThat(assertThrows(Rejected.class, action).status).isEqualTo(status);
    }

    private static String decide(BusinessLab lab, String id, int version, boolean approve) {
        return lab.call(lab.reviewer, "/api/platform/applications/" + id + "/decision", id,
                Map.of("version", version, "decision", approve ? "APPROVED" : "REJECTED",
                        "reason", approve ? "" : "Incomplete proof"));
    }

    private static void onboard(BusinessLab lab, Actor actor, String legal) {
        String id = lab.apply(actor, "submit", legal, lab.upload(actor, "proof"), "DIGITAL");
        decide(lab, id, 1, true);
    }

    private static String extend(BusinessLab lab, Actor actor, int version) {
        String proof = lab.upload(actor, "proof" + version);
        String reply = lab.call(actor, "/api/merchant/extensions", "extend" + version,
                Map.of("contact", "Test Contact", "materials", List.of(proof), "categories", List.of("FOOD")));
        assertThat(MerchantService.JSON.readTree(reply).get("version").asInt()).isEqualTo(version);
        return id(reply);
    }

    private static String id(String reply) {
        return UUID.fromString((String) MerchantService.JSON.readValue(reply, Map.class).get("id")).toString();
    }

    private static String open(BusinessLab lab, Actor actor, String key, String name, String... categories) {
        return lab.call(actor, SHOPS, key, Map.of("name", name, "categories", List.of(categories)));
    }

    private static void allowed(BusinessLab lab, Actor actor, String shop, String code, boolean expected) {
        String reply = lab.call(actor, SHOPS + "/" + shop + "/categories/" + code, "", null);
        assertThat(MerchantService.JSON.readValue(reply, Map.class).get("allowed")).isEqualTo(expected);
    }

    @Test
    void concurrentReplayCreatesOneShopPerOwnerAndMixedRequestsAreAtomic() throws Exception {
        try (var lab = new BusinessLab()) {
            var owner = lab.owner;
            denied(403, () -> open(lab, owner, "first", "Store A", "DIGITAL"));
            onboard(lab, owner, "Example A");
            onboard(lab, lab.other, "Example B");
            denied(400, () -> open(lab, owner, "empty", "Empty"));
            denied(403, () -> open(lab, owner, "mixed", "Mixed", "DIGITAL", "FOOD"));
            assertThat(lab.db.queryForList("SELECT id FROM merchant.shop")).isEmpty();
            assertThat(lab.db.queryForList("SELECT shop_id FROM merchant.shop_category")).isEmpty();

            Callable<String> create = () -> open(lab, owner, "first", "Store A", "DIGITAL");
            var replies = queue(lab, owner, create, create);
            assertThat(replies.get(0)).isEqualTo(replies.get(1));
            String first = id(replies.get(0));
            denied(409, () -> open(lab, owner, "first", "Different", "DIGITAL"));
            String second = id(open(lab, lab.other, "first", "Store B", "DIGITAL"));
            assertThat(second).isNotEqualTo(first);
            assertThat(lab.db.queryForList("SELECT id::text FROM merchant.shop", String.class))
                    .containsExactlyInAnyOrder(first, second);
            assertThat(lab.db.queryForList("""
                    SELECT s.id::text FROM merchant.shop s JOIN merchant.shop_category c
                      ON c.shop_id=s.id AND c.business_id=s.business_id WHERE c.code='DIGITAL'
                    """, String.class)).containsExactlyInAnyOrder(first, second);
            assertThat(lab.call(owner, SHOPS + "/page/0", "", null)).contains(first).doesNotContain(second);
            assertThat(lab.call(lab.other, SHOPS + "/page/0", "", null)).contains(second).doesNotContain(first);
            assertThat(lab.call(owner, SHOPS + "/" + first, "", null)).contains(first, "Store A", "DIGITAL");
            denied(404, () -> lab.call(lab.other, SHOPS + "/" + first, "", null));
            denied(404, () -> lab.call(lab.other, SHOPS + "/" + first + "/categories/DIGITAL", "", null));
        }
    }

    @Test
    void pendingAndRejectedExtensionsLeaveOriginalGrantUsableAndExistingShopUnchanged() throws Exception {
        try (var lab = new BusinessLab()) {
            var owner = lab.owner;
            onboard(lab, owner, "Example A");
            String request = extend(lab, owner, 2);
            denied(403, () -> open(lab, owner, "new", "New Store", "FOOD"));
            String first = id(open(lab, owner, "old", "Old Store", "DIGITAL"));
            decide(lab, request, 2, false);
            denied(403, () -> open(lab, owner, "new", "New Store", "FOOD"));
            allowed(lab, owner, first, "DIGITAL", true);
            decide(lab, extend(lab, owner, 3), 3, true);
            String second = id(open(lab, owner, "new", "New Store", "FOOD", "DIGITAL"));
            allowed(lab, owner, first, "DIGITAL", true);
            allowed(lab, owner, first, "FOOD", false);
            allowed(lab, owner, second, "DIGITAL", true);
            allowed(lab, owner, second, "FOOD", true);
            assertThat(lab.call(owner, SHOPS + "/page/0", "", null)).contains(first, second);
            assertThat(lab.db.queryForList("SELECT code FROM merchant.shop_category WHERE shop_id=?",
                    String.class, UUID.fromString(first))).containsExactly("DIGITAL");
        }
    }

    @Test
    void openingSeesOnlyExtensionsCommittedBeforeItsTurn() throws Exception {
        try (var lab = new BusinessLab()) {
            for (var actor : List.of(lab.owner, lab.other)) {
                onboard(lab, actor, actor == lab.owner ? "Example A" : "Example B");
                String request = extend(lab, actor, 2);
                Callable<String> review = () -> decide(lab, request, 2, true);
                Callable<String> create = () -> open(lab, actor, "shop", "Food Store", "FOOD");
                if (actor == lab.owner) {
                    queue(lab, actor, () -> {
                        denied(403, create::call);
                        return "denied";
                    }, review);
                    assertThat(lab.db.queryForList("SELECT id FROM merchant.shop")).isEmpty();
                    allowed(lab, actor, id(create.call()), "FOOD", true);
                } else {
                    var replies = queue(lab, actor, review, create);
                    allowed(lab, actor, id(replies.get(1)), "FOOD", true);
                }
            }
            assertThat(lab.db.queryForObject("SELECT count(DISTINCT business_id) FROM merchant.shop",
                    Integer.class)).isEqualTo(2);
        }
    }

    // A separate connection gates two independent Spring transactions in a known PostgreSQL lock order.
    private static List<String> queue(BusinessLab lab, Actor actor, Callable<String> first, Callable<String> second)
            throws Exception {
        try (var pool = Executors.newFixedThreadPool(2);
                var gate = Objects.requireNonNull(lab.db.getDataSource()).getConnection()) {
            gate.setAutoCommit(false);
            try (var lock = gate.prepareStatement("SELECT pg_advisory_xact_lock(hashtextextended(?,0))")) {
                lock.setString(1, actor.domain() + actor.id());
                lock.execute();
            }
            var a = pool.submit(first);
            awaitQueue(gate, 1);
            var b = pool.submit(second);
            awaitQueue(gate, 2);
            gate.commit();
            return List.of(a.get(5, TimeUnit.SECONDS), b.get(5, TimeUnit.SECONDS));
        }
    }

    private static void awaitQueue(Connection gate, int expected) throws Exception {
        try (var query = gate.prepareStatement("""
                SELECT count(DISTINCT w.pid) FROM pg_locks g JOIN pg_locks w
                USING (locktype, database, classid, objid, objsubid)
                WHERE g.locktype='advisory' AND g.pid=pg_backend_pid() AND g.granted AND NOT w.granted
                """)) {
            long start = System.nanoTime();
            do {
                try (var result = query.executeQuery()) {
                    if (result.next() && result.getInt(1) == expected) return;
                }
                Thread.sleep(5);
            } while (System.nanoTime() - start < TimeUnit.SECONDS.toNanos(1));
            throw new AssertionError("Expected " + expected + " sessions queued on the merchant lock");
        }
    }
}
