package com.nexamall.trade;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

// Only the explicit local fault harness pauses. No database transaction is held here.
@Component
@Profile("local")
record LocalCheckpoint(@Value("${trade.pause:}") String pause) {
    void reach(String point) {
        boolean armed = point.equals("restocked") && pause.equals("armed-restocked")
                && Files.isRegularFile(Path.of("/tmp/nm-restock-pause"));
        if (pause.equals("armed-delivery")) {
            armed = switch (point) {
                case "confirmed", "recovery-claimed", "restocked" ->
                        Files.isRegularFile(Path.of("/tmp/nm-pause-" + point));
                default -> false;
            };
        }
        if (!armed && !point.equals(pause)) {
            return;
        }
        LoggerFactory.getLogger(LocalCheckpoint.class).info("local-checkpoint={}", point);
        try {
            if (System.in.read() < 0) {
                TimeUnit.SECONDS.sleep(120);
                throw new IllegalStateException("Checkpoint timed out");
            }
        } catch (IOException | InterruptedException failure) {
            throw new IllegalStateException(failure);
        }
    }
}
