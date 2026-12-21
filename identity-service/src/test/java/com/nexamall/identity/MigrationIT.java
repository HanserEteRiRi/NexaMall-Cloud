package com.nexamall.identity;

import static com.nexamall.identity.AccountsIT.ADDRESS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

class MigrationIT {
    @Test
    void upgradePreservesVerifiedCredentialsAndAudit() throws Exception {
        try (var lab = new IdentityLab("4")) {
            var db = lab.db();
            assertThat(db.queryForObject("SELECT to_regclass('identity.client') IS NULL", Boolean.class)).isTrue();
            var account = UUID.randomUUID();
            var request = UUID.randomUUID();
            String password = UUID.randomUUID().toString();
            String hash = PasswordPolicy.encode(password);
            db.update("""
                    INSERT INTO identity.account(id,domain,delivery_email,status,password_hash,credential_version,verified_at)
                    VALUES(?,'BUYER',?,'ACTIVE',?,2,now())
                    """, account, ADDRESS, hash);
            db.update("""
                    INSERT INTO identity.audit(id,request_id,domain,account_id,event)
                    VALUES(gen_random_uuid(),?,'BUYER',?,'RESET')
                    """, request, account);
            assertThat(lab.migrate(null)).isPositive();
            assertThat(lab.migrate(null)).isZero();
            String preserved = db.queryForObject("""
                    SELECT password_hash FROM identity.account
                    WHERE id=? AND domain='BUYER' AND status='ACTIVE' AND delivery_email=?
                    AND verified_at IS NOT NULL AND credential_version=2
                    """, String.class, account, ADDRESS);
            assertTrue(hash.equals(preserved) && PasswordPolicy.matches(password, preserved));
            assertThat(db.queryForObject("""
                    SELECT count(*) FROM identity.audit
                    WHERE account_id=? AND request_id=? AND domain='BUYER' AND event='RESET'
                    """, Integer.class, account, request)).isEqualTo(1);
            assertReadOnlyClients(lab);
        }
    }

    @Test
    void freshInstallRegistersThreeReadOnlyClientsOnce() throws Exception {
        try (var lab = new IdentityLab()) {
            assertThat(lab.migrate(null)).isZero();
            assertReadOnlyClients(lab);
        }
    }

    private static void assertReadOnlyClients(IdentityLab lab) throws SQLException {
        var runtime = lab.runtime();
        assertThat(runtime.queryForList("SELECT domain FROM identity.client", String.class))
                .containsExactlyInAnyOrder("BUYER", "MERCHANT", "PLATFORM");
        assertThat(runtime.queryForObject("""
                SELECT count(DISTINCT client_id)=3 AND count(DISTINCT redirect_uri)=3
                    AND count(DISTINCT audience)=3 AND count(scope)=3 FROM identity.client
                """, Boolean.class)).isTrue();
        try (var connection = runtime.getDataSource().getConnection();
                var sql = connection.createStatement()) {
            for (String forbidden : List.of(
                    "INSERT INTO identity.client SELECT * FROM identity.client WHERE false",
                    "UPDATE identity.client SET scope=scope",
                    "DELETE FROM identity.client",
                    "ALTER TABLE identity.client ADD COLUMN forbidden int")) {
                var denied = assertThrows(SQLException.class, () -> sql.execute(forbidden), forbidden);
                assertThat(denied.getSQLState()).as(forbidden).isEqualTo("42501");
            }
        }
    }
}
