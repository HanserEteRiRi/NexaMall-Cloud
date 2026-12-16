package com.nexamall.trade;

import java.time.DateTimeException;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class NoticeInbox {
    private final NoticeMapper notices;
    private final TradeMapper trades;

    NoticeInbox(NoticeMapper notices, TradeMapper trades) {
        this.notices = notices;
        this.trades = trades;
    }

    @Transactional
    public String receive(ConsumerRecord<String, String> record) {
        PaymentEvent event;
        try {
            event = PaymentEvent.decode(record.key(), record.value());
        } catch (IllegalArgumentException | DateTimeException invalid) {
            return isolate(record, "INVALID");
        }
        // Serialize projection changes per purchase, including its first event.
        if (trades.lock(event.purchaseId()) == null) {
            return isolate(record, "UNKNOWN_PURCHASE");
        }
        String prior = notices.received(event.eventId());
        if (prior != null) {
            return prior.equals(record.value()) ? "DUPLICATE" : isolate(record, "ID_CONFLICT");
        }
        Long last = notices.sequence(event.purchaseId());
        long expected = last == null ? 1 : last + 1;
        if (event.sequenceNo() != expected) {
            return isolate(record, event.sequenceNo() > expected ? "GAP" : "STALE");
        }
        notices.accept(event, record.value());
        if (notices.project(event) != 1) {
            throw new IllegalStateException("Concurrent notice change");
        }
        notices.resolved(record.key(), record.value());
        return "APPLIED";
    }

    private String isolate(ConsumerRecord<String, String> record, String reason) {
        notices.isolate(record.topic(), record.partition(), record.offset(), record.key(), record.value(), reason);
        return reason;
    }
}
