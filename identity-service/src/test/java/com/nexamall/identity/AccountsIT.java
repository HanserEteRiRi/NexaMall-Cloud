package com.nexamall.identity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;

class AccountsIT {
    static final String ADDRESS = "Case.Test+one@example.invalid";
    static final Map<String, String> MAIL = Map.of("email", ADDRESS);

    @Test
    void oneAddressThreeIndependentDomainsWithNoClientSelectedRights() throws Exception {
        try (var lab = new IdentityLab()) {
            var db = lab.db();
            db.update("""
                    INSERT INTO identity.account(id,domain,delivery_email,status)
                    VALUES(gen_random_uuid(),'PLATFORM',?,'AWAITING_BINDING')
                    """, ADDRESS);
            try (var app = lab.start()) {
                for (String forbidden : Set.of("/platform/register", "/staff/register", "/merchant/staff/register")) {
                    assertEquals(404, app.post(forbidden, MAIL).statusCode());
                }
                for (String field : Set.of("role", "domain", "password", "status", "shop")) {
                    assertEquals(400, app.post("/merchant/register",
                            Map.of("email", ADDRESS, field, "PLATFORM")).statusCode());
                }
                assertEquals(202, app.post("/merchant/register", MAIL).statusCode());
                assertEquals(202, app.post("/buyer/register", Map.of("email", "  " + ADDRESS + " ")).statusCode());
                assertEquals(202, app.post("/buyer/register", Map.of("email", ADDRESS.toLowerCase(
                        java.util.Locale.ROOT))).statusCode());
                assertEquals(3, db.queryForObject("SELECT count(distinct id) FROM identity.account", Integer.class));
                assertEquals(3, db.queryForObject("SELECT count(*) FROM identity.account WHERE delivery_email=? "
                        + "AND password_hash IS NULL AND credential_version=0", Integer.class, ADDRESS));
                assertEquals(2, db.queryForObject("SELECT count(*) FROM identity.audit WHERE event='REGISTERED'",
                        Integer.class));
                assertThrows(DataIntegrityViolationException.class, () ->
                        db.update("UPDATE identity.account SET status='ACTIVE' WHERE domain='PLATFORM'"));
                assertEquals(1, db.update("UPDATE identity.account SET status='DISABLED' "
                        + "WHERE domain='BUYER' AND status='PENDING'"));
            }
            try (var restarted = lab.start()) {
                assertEquals("ACCEPTED", restarted.post("/buyer/register", MAIL).body());
                assertEquals("DISABLED", db.queryForObject("SELECT status FROM identity.account "
                        + "WHERE domain='BUYER'", String.class));
                assertEquals("AWAITING_BINDING", db.queryForObject("SELECT status FROM identity.account "
                        + "WHERE domain='PLATFORM'", String.class));
                assertEquals("PENDING", db.queryForObject("SELECT status FROM identity.account "
                        + "WHERE domain='MERCHANT'", String.class));
            }
            lab.assertRedacted(ADDRESS);
        }
    }

    @Test
    void competingRegistrationsHaveOneWinner() throws Exception {
        try (var lab = new IdentityLab(); var app = lab.start(); var pool = Executors.newFixedThreadPool(4)) {
            var barrier = new CyclicBarrier(4);
            var jobs = new java.util.ArrayList<java.util.concurrent.Future<Integer>>();
            for (int i = 0; i < 4; i++) {
                jobs.add(pool.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    return app.post("/buyer/register", MAIL).statusCode();
                }));
            }
            for (var job : jobs) assertEquals(202, job.get(25, TimeUnit.SECONDS));
            assertEquals(1, lab.db().queryForObject("SELECT count(*) FROM identity.account", Integer.class));
            assertEquals(1, lab.db().queryForObject("SELECT count(*) FROM identity.audit WHERE event='REGISTERED'",
                    Integer.class));
            lab.assertRedacted(ADDRESS);
        }
    }
}
