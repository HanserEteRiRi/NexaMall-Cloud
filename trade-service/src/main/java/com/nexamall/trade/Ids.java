package com.nexamall.trade;

import java.util.UUID;

final class Ids {
    private Ids() {}

    static UUID v7() {
        UUID random = UUID.randomUUID();
        return new UUID((System.currentTimeMillis() << 16) | 0x7000L | (random.getMostSignificantBits() & 0xfffL),
                random.getLeastSignificantBits());
    }
}
