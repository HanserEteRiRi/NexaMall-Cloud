package com.nexamall.identity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.Test;

class VerificationIT {
    static void await(BooleanSupplier satisfied) throws InterruptedException {
        long until = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!satisfied.getAsBoolean()) {
            assertTrue(System.nanoTime() < until, "Database observation timed out");
            Thread.sleep(30);
        }
    }

    static void allowResend(IdentityLab lab, String purpose) {
        lab.db().update("""
                UPDATE identity.challenge SET issued_at=issued_at-interval '90 seconds'
                WHERE domain='BUYER' AND purpose=?
                """, purpose);
    }

    @Test
    void retryAfterDeliveryFailureResendAndLateMail() throws Exception {
        try (var lab = new IdentityLab(); var mail = new TestMailbox(); var app = lab.start(mail.options())) {
            mail.failNext();
            assertEquals(202, app.post("/buyer/register", AccountsIT.MAIL).statusCode());
            await(() -> lab.db().queryForObject("SELECT state='FAILED' FROM identity.challenge", Boolean.class));
            assertEquals(0, mail.count());
            allowResend(lab, "ACTIVATE");
            var accepted = app.post("/buyer/register", AccountsIT.MAIL);
            var first = mail.take();
            assertTrue(first.email().equals(AccountsIT.ADDRESS));
            assertEquals("BUYER", first.domain());
            assertEquals("ACTIVATE", first.purpose());
            assertEquals("ACCEPTED", accepted.body());
            assertEquals(202, app.post("/buyer/register", AccountsIT.MAIL).statusCode());
            assertEquals(1, lab.db().queryForObject("SELECT count(*) FROM identity.audit WHERE event='THROTTLED'",
                    Integer.class));
            assertEquals(1, mail.count());
            allowResend(lab, "ACTIVATE");
            assertEquals(202, app.post("/buyer/register", AccountsIT.MAIL).statusCode());
            var second = mail.take();
            assertFalse(first.token().equals(second.token()));
            assertEquals("REPLACED", state(lab, first));
            assertEquals("ISSUED", state(lab, second));
            assertTrue(lab.db().queryForObject("SELECT bool_and(octet_length(digest)=32) FROM identity.challenge",
                    Boolean.class));
            assertEquals(900, lab.db().queryForObject("SELECT extract(epoch FROM expires_at-issued_at)::int "
                    + "FROM identity.challenge WHERE state='ISSUED'", Integer.class));
            lab.assertRedacted(first.email(), first.token(), second.token());
        }
    }

    private static String state(IdentityLab lab, TestMailbox.Message message) {
        return lab.db().queryForObject("SELECT state FROM identity.challenge WHERE id=?::uuid", String.class,
                message.token().substring(0, 36));
    }

    @Test
    void attemptsAndExpiryPersistButWrongDomainAndPurposeNeverChangeThem() throws Exception {
        try (var lab = new IdentityLab(); var mail = new TestMailbox(); var app = lab.start(mail.options())) {
            var config = new Configuration(new Environment("isolated", new JdbcTransactionFactory(),
                    lab.runtime().getDataSource()));
            config.addMapper(Challenges.class);
            config.addMapper(IdentityStore.class);
            try (var session = new SqlSessionFactoryBuilder().build(config).openSession()) {
                var service = new Verification(session.getMapper(IdentityStore.class),
                        session.getMapper(Challenges.class), 900, 60);
                app.post("/buyer/register", AccountsIT.MAIL);
                String request = UUID.randomUUID().toString();
                var first = mail.take();
                assertNull(service.consume("MERCHANT", "ACTIVATE", first.token(), request));
                assertNull(service.consume("BUYER", "RESET", first.token(), request));
                session.commit();
                assertEquals(0, lab.db().queryForObject("SELECT attempts FROM identity.challenge", Integer.class));
                String wrong = first.token().substring(0, 37) + "z".repeat(43);
                for (int i = 0; i < 5; i++) {
                    assertNull(service.consume("BUYER", "ACTIVATE", wrong, request));
                    session.commit();
                }
                assertEquals("EXHAUSTED", state(lab, first));
                assertNull(service.consume("BUYER", "ACTIVATE", first.token(), request));
                session.commit();
                allowResend(lab, "ACTIVATE");
                app.post("/buyer/register", AccountsIT.MAIL);
                var expired = mail.take();
                lab.db().update("UPDATE identity.challenge SET issued_at=now()-interval '15 minutes', "
                        + "expires_at=now() WHERE state='ISSUED'");
                assertNull(service.consume("BUYER", "ACTIVATE", expired.token(), request));
                session.commit();
                assertEquals("EXPIRED", state(lab, expired));
                app.post("/buyer/register", AccountsIT.MAIL);
                var current = mail.take();
                assertNotNull(service.consume("BUYER", "ACTIVATE", current.token(), request));
                session.rollback();
                assertEquals("ISSUED", state(lab, current));
                lab.assertRedacted(first.token(), expired.token(), current.token(), first.email());
            }
        }
    }
}
