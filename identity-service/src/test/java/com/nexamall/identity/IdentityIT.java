package com.nexamall.identity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.net.http.HttpResponse;
import java.sql.SQLException;
import java.util.UUID;

import org.junit.jupiter.api.Test;

class IdentityIT {
    @Test
    void packagedServiceUsesIsolatedRuntimeRoleAndCorrelatesErrors() throws Exception {
        try (var lab = new IdentityLab(); var service = lab.start()) {
            assertThat(service.pid()).isNotEqualTo(ProcessHandle.current().pid());
            var health = service.get("/health");
            assertThat(health.statusCode()).isEqualTo(200);
            assertThat(health.body().strip()).isEqualTo("OK");
            var discovery = service.get("/.well-known/openid-configuration");
            assertThat(discovery.statusCode()).isEqualTo(200);
            assertThat(discovery.body()).contains(SecurityConfig.ISSUER + "/oauth2/authorize")
                    .doesNotContain("registration_endpoint");
            assertThat(service.get("/oauth2/jwks").statusCode()).isEqualTo(200);
            assertThat(service.post("/connect/register", java.util.Map.of()).statusCode()).isGreaterThanOrEqualTo(400);
            var missing = service.get("/missing");
            assertThat(missing.statusCode()).isEqualTo(404);
            assertThat(missing.body().strip()).isEqualTo("NOT_FOUND");
            assertThat(requestId(missing)).isNotEqualTo(requestId(health));

            assertThat(lab.db().queryForObject("SELECT current_user", String.class)).isEqualTo("identity_migrate");
            assertThat(lab.db().queryForObject("SELECT count(*) FROM flyway_schema_history WHERE success", Long.class))
                    .isPositive();
            for (boolean migration : new boolean[]{true, false}) {
                var denied = assertThrows(SQLException.class, () -> {
                    try (var ignored = lab.otherDatabase(migration).getConnection()) {
                        throw new AssertionError("Unexpected cross-database access");
                    }
                });
                assertThat(denied.getSQLState()).isEqualTo("42501");
            }
            try (var connection = lab.runtime().getDataSource().getConnection();
                    var sql = connection.createStatement()) {
                for (String forbidden : new String[]{
                        "CREATE TABLE identity.forbidden(id int)",
                        "CREATE TABLE public.forbidden(id int)",
                        "CREATE TEMP TABLE forbidden(id int)",
                        "CREATE SCHEMA forbidden",
                        "ALTER TABLE identity.audit ADD COLUMN forbidden int",
                        "SELECT * FROM flyway_schema_history",
                        "SELECT * FROM identity.audit",
                        "UPDATE identity.audit SET event='forbidden'",
                        "DELETE FROM identity.audit"}) {
                    var denied = assertThrows(SQLException.class, () -> sql.execute(forbidden), forbidden);
                    assertThat(denied.getSQLState()).as(forbidden).isEqualTo("42501");
                }
            }
            System.out.printf("M7-A.1 childPid=%d health=200 missing=404 crossDbDenied=2 sqlDenied=9%n", service.pid());
        }
    }

    private static UUID requestId(HttpResponse<String> response) {
        return UUID.fromString(response.headers().firstValue("X-Request-Id").orElseThrow());
    }
}
