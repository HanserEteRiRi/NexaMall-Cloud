package com.nexamall.identity;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.nexamall.fixtures.TestPki;

final class PcOrders implements AutoCloseable {
    private final TradeLab db;
    final String password = Login.random();
    private final Map<String, String> env;
    private final List<String> snapshot;
    private EdgeChild server;
    private boolean running;

    static String freePort() throws IOException {
        try (var socket = new ServerSocket()) {
            socket.bind(new InetSocketAddress("127.0.0.1", 0));
            return Integer.toString(socket.getLocalPort());
        }
    }

    PcOrders(IdentityLab identity, TestPki pki, String publicKey, String grpc) throws Exception {
        db = new TradeLab();
        try {
            UUID subject = UUID.randomUUID();
            identity.db().update("""
                    INSERT INTO identity.account(id,domain,delivery_email,status,password_hash,credential_version,verified_at)
                    VALUES (?,'BUYER','orders@example.invalid','ACTIVE',?,1,now())
                    """, subject, PasswordPolicy.encode(password));
            db.bind(subject, 7);
            db.pageExamples();
            snapshot = db.snapshot();
            env = new HashMap<>(db.readerEnv());
            env.put("TRADE_ROLE", "orders");
            env.put("NM_TLS_DIR", pki.dir("trade").toString());
            env.put("IDENTITY_PUBLIC_KEY", publicKey);
            env.put("NM_GRPC_PORT", grpc);
            env.put("ORDER_PORT", freePort());
            start();
        } catch (Exception | Error failure) {
            db.close();
            throw failure;
        }
    }

    String port() {
        return env.get("ORDER_PORT");
    }

    void start() throws Exception {
        if (running) throw new IllegalStateException();
        server = new EdgeChild("trade", env);
        running = true;
    }

    void stop() throws Exception {
        if (!running) throw new IllegalStateException();
        server.close();
        running = false;
        server.assertRedacted("orders@example.invalid");
    }

    @Override
    public void close() throws Exception {
        try (db) {
            if (running) stop();
            assertEquals(snapshot, db.snapshot(), "Order browsing must not modify the trade database");
            System.out.println("pc count trade-writes=0");
        }
    }
}
