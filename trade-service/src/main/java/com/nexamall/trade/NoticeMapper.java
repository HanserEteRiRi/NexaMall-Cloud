package com.nexamall.trade;

import java.util.UUID;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
interface NoticeMapper {
    @Select("""
            SELECT event_id, purchase_id, sequence_no, expires_at FROM trade.outbox
             WHERE purchase_id=#{id} AND event_type='AWAITING_PAYMENT'
            """)
    PaymentEvent event(@Param("id") UUID id);

    @Select("SELECT payload FROM trade.inbox WHERE responsibility='payment-notice' AND event_id=#{id}")
    String received(@Param("id") UUID id);

    @Select("SELECT sequence_no FROM trade.notice WHERE purchase_id=#{id} FOR UPDATE")
    Long sequence(@Param("id") UUID id);

    @Insert("""
            INSERT INTO trade.inbox (responsibility, event_id, purchase_id, sequence_no, payload)
            VALUES ('payment-notice', #{e.eventId}, #{e.purchaseId}, #{e.sequenceNo}, #{payload})
            """)
    void accept(@Param("e") PaymentEvent event, @Param("payload") String payload);

    @Insert("""
            INSERT INTO trade.notice (purchase_id, event_id, sequence_no, expires_at)
            VALUES (#{e.purchaseId}, #{e.eventId}, #{e.sequenceNo}, #{e.expiresAt})
            ON CONFLICT (purchase_id) DO UPDATE
              SET event_id=excluded.event_id, sequence_no=excluded.sequence_no, expires_at=excluded.expires_at
            WHERE trade.notice.sequence_no + 1 = excluded.sequence_no
            """)
    int project(@Param("e") PaymentEvent event);

    @Insert("""
            INSERT INTO trade.isolated (topic, partition_no, offset_no, message_key, payload, reason)
            VALUES (#{topic}, #{partition}, #{offset}, #{key}, #{payload}, #{reason})
            ON CONFLICT DO NOTHING
            """)
    void isolate(@Param("topic") String topic, @Param("partition") int partition, @Param("offset") long offset,
                 @Param("key") String key, @Param("payload") String payload, @Param("reason") String reason);

    @Update("""
            UPDATE trade.isolated SET resolved_at=clock_timestamp()
             WHERE message_key=#{key} AND payload=#{payload} AND resolved_at IS NULL
            """)
    void resolved(@Param("key") String key, @Param("payload") String payload);
}
