package com.nexamall.identity;

import static org.junit.jupiter.api.Assertions.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class KeyIT {
    @Test
    void restartRequiresSameDeploymentKeys() throws Exception {
        try (var lab=new IdentityLab()) {
            String keys;
            try (var app=lab.start()) {
                keys=app.get("/oauth2/jwks").body();
            }
            assertThrows(AssertionError.class,()->lab.start(Map.of("IDENTITY_SIGNING_KEY","")));
            assertThrows(AssertionError.class,()->lab.start(Map.of("IDENTITY_WRAP_KEY",
                    Base64.getEncoder().encodeToString(new byte[32]))));
            try (var app=lab.start()) {
                assertTrue(keys.equals(app.get("/oauth2/jwks").body()));
            }
        }
    }
}
