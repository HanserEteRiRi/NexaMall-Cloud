package com.nexamall.trade;

import java.time.Instant;
import java.util.UUID;

// Fixed v1 wire fields, in UTC, without any customer-supplied strings.
record PaymentEvent(UUID eventId, UUID purchaseId, long sequenceNo, Instant expiresAt) {
    String encode() {
        return eventId + "|" + purchaseId + "|" + sequenceNo + "|AWAITING_PAYMENT|" + expiresAt;
    }

    static PaymentEvent decode(String key, String value) {
        String[] fields = value == null ? new String[0] : value.split("[|]", -1);
        if (fields.length != 5 || !fields[1].equals(key) || !"AWAITING_PAYMENT".equals(fields[3])) {
            throw new IllegalArgumentException("Invalid event envelope");
        }
        var event = new PaymentEvent(UUID.fromString(fields[0]), UUID.fromString(fields[1]),
                Long.parseLong(fields[2]), Instant.parse(fields[4]));
        if (event.eventId.version() != 7 || event.eventId.variant() != 2 || event.sequenceNo <= 0
                || !event.encode().equals(value)) {
            throw new IllegalArgumentException("Invalid event fields");
        }
        return event;
    }
}
