package com.nexamall.gateway;

import com.nexamall.access.PcNetwork;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PcNetworkTest {
    @Test
    void fixedTargetsRequireOptIn() {
        var local = PcNetwork.check("trade", Map.of("TRADE_ROLE", "worker"));
        assertEquals("127.0.0.1", local.host("identity"));
        assertEquals("127.0.0.1", local.bind());
        var env = new HashMap<>(Map.of("NM_PC_NETWORK", "isolated", "NM_TLS_DIR", "/run/tls",
                "GATEWAY_PORT", "9080", "IDENTITY_PORT", "9441", "MERCHANT_PORT", "9444", "ORDER_PORT", "9445"));
        var isolated = PcNetwork.check("gateway", env);
        assertEquals("0.0.0.0", isolated.bind());
        assertEquals("identity.pc.svc.cluster.local", isolated.host("identity"));
        assertEquals("http://127.0.0.1:9081", com.nexamall.access.AccessPolicy.ISSUER);
        assertThrows(IllegalArgumentException.class, () -> isolated.host("other"));
        env.put("ORDER_CANARY", "true");
        assertThrows(IllegalArgumentException.class, () -> PcNetwork.check("gateway", env));
        env.put("ORDER_ALT_PORT", "9446");
        assertEquals(isolated, PcNetwork.check("gateway", env));
        for (String bad : new String[]{"9081", "9445", "65536", "-1", "0"}) {
            env.put("IDENTITY_PORT", bad);
            assertThrows(IllegalArgumentException.class, () -> PcNetwork.check("gateway", env));
        }
        env.remove("IDENTITY_PORT");
        assertThrows(IllegalArgumentException.class, () -> PcNetwork.check("gateway", env));
    }

    @Test
    void readerCannotBecomeAWorker() {
        assertThrows(IllegalArgumentException.class, () -> PcNetwork.check("identity", Map.of(
                "NM_PC_NETWORK", "isolated", "NM_TLS_DIR", "/run/tls", "IDENTITY_MODE", "serve",
                "IDENTITY_BOOTSTRAP_EMAIL", "forbidden")));
        var env = new HashMap<>(Map.of("NM_PC_NETWORK", "isolated", "NM_TLS_DIR", "/run/tls",
                "TRADE_ROLE", "orders", "ORDER_PORT", "9445", "NM_GRPC_PORT", "9442"));
        assertEquals(PcNetwork.ISOLATED, PcNetwork.check("trade", env));
        assertThrows(IllegalArgumentException.class, () -> PcNetwork.check("trade", env, "--server.port=0"));
        env.put("TRADE_ROLE", "worker");
        assertThrows(IllegalArgumentException.class, () -> PcNetwork.check("trade", env));
        env.put("NM_PC_NETWORK", "custom");
        assertThrows(IllegalArgumentException.class, () -> PcNetwork.check("trade", env));
    }
}
