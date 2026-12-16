package com.nexamall.inventory;

import java.util.Optional;
import java.util.UUID;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
interface ReservationMapper {

    String FIND = """
            SELECT reservation_id, shop_id, sku_id, quantity, status
              FROM inventory_reservation
             WHERE reservation_id = #{id}
            """;

    @Select(FIND)
    Optional<Reservation> find(@Param("id") UUID id);

    @Select(FIND + " FOR UPDATE")
    Optional<Reservation> lock(@Param("id") UUID id);

    @Select("SELECT coalesce(sum(quantity),0) FROM inventory_restock WHERE reservation_id=#{id}")
    long returned(@Param("id") UUID id);

    @Select("""
            SELECT reservation_id=#{id} AND quantity=#{qty} FROM inventory_restock
             WHERE refund_line_id=#{line}
            """)
    Optional<Boolean> matches(@Param("line") UUID line, @Param("id") UUID id, @Param("qty") int qty);

    @Insert("""
            INSERT INTO inventory_restock(refund_line_id,reservation_id,quantity)
            VALUES (#{line},#{id},#{qty}) ON CONFLICT DO NOTHING
            """)
    int recordReturn(@Param("line") UUID line, @Param("id") UUID id, @Param("qty") int qty);

    @Insert("""
            INSERT INTO inventory_reservation (reservation_id, shop_id, sku_id, quantity, status)
            VALUES (#{request.reservationId}, #{request.shopId}, #{request.skuId}, #{request.quantity}, #{request.status})
            ON CONFLICT (reservation_id) DO NOTHING
            """)
    int claim(@Param("request") Reservation request);

    @Update("""
            UPDATE inventory_reservation SET status = #{next}
             WHERE reservation_id = #{id} AND status = 'RESERVED'
            """)
    int changeReserved(@Param("id") UUID id, @Param("next") Reservation.Status next);
}
