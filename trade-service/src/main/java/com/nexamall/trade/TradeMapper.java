package com.nexamall.trade;

import java.util.UUID;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
interface TradeMapper {
    record Purchase(UUID id, String request, String phase) {}

    @Select("""
            SELECT id, request, phase FROM trade.purchase
             WHERE buyer_id = #{buyer} AND submit_key = #{key}
            """)
    Purchase find(@Param("buyer") long buyer, @Param("key") String key);

    @Insert("""
            INSERT INTO trade.purchase (id, buyer_id, submit_key, request, currency, total, phase)
            VALUES (#{id}, #{buyer}, #{key}, #{request}, 'JPY', #{total}, 'PREPARING')
            ON CONFLICT (buyer_id, submit_key) DO NOTHING
            """)
    int claim(@Param("id") UUID id, @Param("buyer") long buyer, @Param("key") String key,
              @Param("request") String request, @Param("total") long total);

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
