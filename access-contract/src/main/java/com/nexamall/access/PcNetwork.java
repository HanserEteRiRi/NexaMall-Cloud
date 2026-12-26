package com.nexamall.access;

import java.util.Map;
import java.util.Set;

/** Discovery never changes the public issuer, callbacks or allowed browser origins. */
public enum PcNetwork {
    LOCAL, ISOLATED;

    public static PcNetwork current() {
        return mode(System.getenv());
    }

    private static PcNetwork mode(Map<String, String> env) {
        return switch (env.getOrDefault("NM_PC_NETWORK", "local")) {
            case "local" -> LOCAL;
            case "isolated" -> ISOLATED;
            default -> throw new IllegalArgumentException("Unknown PC network");
        };
    }

    public String bind() {
        return this == LOCAL ? "127.0.0.1" : "0.0.0.0";
    }

    public String host(String role) {
        if (!Set.of("identity", "merchant", "trade", "gateway").contains(role)) {
            throw new IllegalArgumentException("Unknown service");
        }
        return this == LOCAL ? "127.0.0.1" : role + ".pc.svc.cluster.local";
    }

    public static PcNetwork check(String role, Map<String, String> env, String... args) {
        var network = mode(env);
        if (network == LOCAL) return network;
        if (args.length != 0 || env.containsKey("SPRING_PROFILES_ACTIVE") || env.containsKey("TRADE_ACTION")
                || env.containsKey("SERVER_ADDRESS") || env.containsKey("SERVER_PORT")
                || env.containsKey("SPRING_APPLICATION_JSON")) {
            throw new IllegalArgumentException("Conflicting deployment settings");
        }
        require(env, "NM_TLS_DIR", "/run/tls");
        switch (role) {
            case "identity" -> {
                require(env, "IDENTITY_MODE", "serve");
                if (env.containsKey("IDENTITY_BOOTSTRAP_EMAIL")) {
                    throw new IllegalArgumentException("Bootstrap is a separate job");
                }
                require(env, "IDENTITY_PORT", "9081");
                require(env, "NM_STATUS_PORT", "9441");
                require(env, "NM_GRPC_PORT", "9442");
                require(env, "NM_MERCHANT_GRPC_PORT", "9443");
                require(env, "IDENTITY_MAIL_PORT", "9600");
                require(env, "NM_ACCOUNT_DIST", "/pages/account");
            }
            case "gateway" -> {
                require(env, "GATEWAY_PORT", "9080");
                require(env, "IDENTITY_PORT", "9441");
                require(env, "MERCHANT_PORT", "9444");
                require(env, "ORDER_PORT", "9445");
                if (env.containsKey("ORDER_ALT_PORT") || Boolean.parseBoolean(env.get("ORDER_CANARY"))) {
                    require(env, "ORDER_ALT_PORT", "9446");
                }
            }
            case "merchant" -> {
                require(env, "MERCHANT_MODE", "serve");
                require(env, "MERCHANT_PORT", "9444");
                require(env, "NM_MERCHANT_GRPC_PORT", "9443");
                require(env, "MERCHANT_MAIL_PORT", "9600");
            }
            case "trade" -> {
                require(env, "TRADE_ROLE", "orders");
                require(env, "ORDER_PORT", "9445");
                require(env, "NM_GRPC_PORT", "9442");
            }
            default -> throw new IllegalArgumentException("Unknown PC process");
        }
        return network;
    }

    private static void require(Map<String, String> env, String key, String value) {
        if (!value.equals(env.get(key))) throw new IllegalArgumentException("Invalid deployment setting: " + key);
    }
}
