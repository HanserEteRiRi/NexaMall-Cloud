package com.nexamall.trade;

import java.util.List;
import java.util.UUID;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
interface TradeMapper {
    record Purchase(UUID id, String request, String phase) {}
    record Line(UUID reservationId, long shopId, long skuId, int quantity, String state) {}

    @Select("SELECT phase FROM trade.purchase WHERE id = #{id} FOR UPDATE")
    String lock(@Param("id") UUID id);

    @Select("""
            SELECT reservation_id, shop_id, sku_id, quantity, state FROM trade.line
             WHERE purchase_id = #{id} ORDER BY shop_id, sku_id FOR UPDATE
            """)
    List<Line> lines(@Param("id") UUID id);

    @Update("""
            UPDATE trade.line SET state = #{next}
             WHERE reservation_id = #{id} AND state = #{expected}
            """)
    int move(@Param("id") UUID id, @Param("expected") String expected, @Param("next") String next);

    @Update("""
            UPDATE trade.line SET state=#{next}, last_failure=#{failure}, failure_trace=#{trace}
             WHERE reservation_id=#{id} AND state='RESERVING'
            """)
    int failReserve(@Param("id") UUID id, @Param("next") String next, @Param("failure") String failure,
                    @Param("trace") UUID trace);

    @Update("""
            UPDATE trade.line
               SET state=CASE WHEN #{review} OR compensation_failures >= 2 THEN 'REVIEW' ELSE state END,
                   compensation_failure=#{failure}, compensation_trace=#{trace},
                   compensation_failures=compensation_failures+1
             WHERE reservation_id=#{id} AND state=#{expected}
            """)
    int failCompensation(@Param("id") UUID id, @Param("expected") String expected,
                         @Param("failure") String failure, @Param("trace") UUID trace, @Param("review") boolean review);

    @Update("""
            UPDATE trade.purchase SET phase = #{phase},
                   expires_at = CASE WHEN #{phase} = 'AWAITING_PAYMENT'
                                     THEN now() + #{expirySeconds} * interval '1 second' END
             WHERE id = #{id}
            """)
    void transition(@Param("id") UUID id, @Param("phase") String phase, @Param("expirySeconds") int expirySeconds);

    @Insert("""
            INSERT INTO trade.outbox (event_id, purchase_id, event_type, sequence_no, expires_at)
            SELECT #{event}, id, phase, 1, expires_at FROM trade.purchase WHERE id = #{id}
            """)
    void enqueue(@Param("id") UUID id, @Param("event") UUID event);

    @Insert("""
            INSERT INTO trade.work (purchase_id, kind, due_at)
            SELECT purchase_id, 'DUE', expires_at FROM trade.outbox WHERE event_id = #{event}
            UNION ALL
            SELECT purchase_id, 'PUBLISH', created_at FROM trade.outbox WHERE event_id = #{event}
            """)
    void schedule(@Param("event") UUID event);

    @Select("""
            SELECT id, request, phase FROM trade.purchase
             WHERE buyer_id = #{buyer} AND submit_key = #{key}
            """)
    Purchase find(@Param("buyer") long buyer, @Param("key") String key);

    @Insert("""
            INSERT INTO trade.purchase (id, buyer_id, submit_key, request, currency, total, phase, origin_context)
            VALUES (#{id}, #{buyer}, #{key}, #{request}, 'JPY', #{total}, 'PREPARING', #{origin})
            ON CONFLICT (buyer_id, submit_key) DO NOTHING
            """)
    int claim(@Param("id") UUID id, @Param("buyer") long buyer, @Param("key") String key,
              @Param("request") String request, @Param("total") long total, @Param("origin") String origin);

    @Insert("""
            INSERT INTO trade.shop_order (purchase_id, shop_id, total)
            VALUES (#{id}, #{shop}, #{total})
            """)
    void insertShop(@Param("id") UUID id, @Param("shop") long shop, @Param("total") long total);

    @Insert("""
            INSERT INTO trade.line (purchase_id, shop_id, sku_id, quantity, unit_price, reservation_id, state)
            VALUES (#{id}, #{shop}, #{sku}, #{quantity}, #{price}, #{reservation}, 'NEW')
            """)
    void insertLine(@Param("id") UUID id, @Param("shop") long shop, @Param("sku") long sku,
                    @Param("quantity") int quantity, @Param("price") long price, @Param("reservation") UUID reservation);
}
