package com.nexamall.identity;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

final class TestMailbox implements AutoCloseable {
    private final HttpServer server;
    private final LinkedBlockingQueue<Message> messages = new LinkedBlockingQueue<>();
    private final AtomicInteger received = new AtomicInteger();
    private final AtomicBoolean fail = new AtomicBoolean();

    TestMailbox() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::deliver);
        server.start();
    }

    Map<String, String> options() {
        return Map.of("IDENTITY_MAIL_PORT", Integer.toString(server.getAddress().getPort()));
    }

    Message take() throws InterruptedException {
        var message = messages.poll(10, TimeUnit.SECONDS);
        if (message == null) throw new AssertionError("Timed out waiting for simulated delivery");
        return message;
    }

    Message poll() {
        return messages.poll();
    }

    int count() {
        return received.get();
    }

    void failNext() {
        fail.set(true);
    }

    private void deliver(HttpExchange exchange) throws IOException {
        try (exchange) {
            if (!"/deliver".equals(exchange.getRequestURI().toString())) {
                exchange.sendResponseHeaders(404, -1);
                return;
            }
            if (!"POST".equals(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(405, -1);
                return;
            }
            byte[] body = exchange.getRequestBody().readNBytes(4097);
            String text = new String(body, StandardCharsets.US_ASCII);
            String[] fields = text.split("\n", -1);
            if (body.length > 4096 || fields.length != 4 || text.chars().anyMatch(c -> c != '\n' && (c < 32 || c > 126))
                    || fields[0].isEmpty() || fields[1].isEmpty() || fields[2].isEmpty() || fields[3].isEmpty()) {
                exchange.sendResponseHeaders(400, -1);
                return;
            }
            if (fail.getAndSet(false)) {
                exchange.sendResponseHeaders(503, -1);
                return;
            }
            received.incrementAndGet();
            messages.add(new Message(fields[0], fields[1], fields[2], fields[3]));
            exchange.sendResponseHeaders(204, -1);
        }
    }

    @Override
    public void close() {
        server.stop(0);
        messages.clear();
    }

    record Message(String domain, String purpose, String email, String token) {
        @Override
        public String toString() {
            return "Message[redacted]";
        }
    }
}
