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

    @Select("""
            SELECT reservation_id, shop_id, sku_id, quantity, status
              FROM inventory_reservation
             WHERE reservation_id = #{id}
            """)
    Optional<Reservation> find(@Param("id") UUID id);

    @Insert("""
            INSERT INTO inventory_reservation (reservation_id, shop_id, sku_id, quantity, status)
            VALUES (#{request.reservationId}, #{request.shopId}, #{request.skuId}, #{request.quantity}, 'RESERVED')
            ON CONFLICT (reservation_id) DO NOTHING
            """)
    int claim(@Param("request") Reservation request);

    @Update("""
            UPDATE inventory_reservation SET status = 'REJECTED'
             WHERE reservation_id = #{id} AND status = 'RESERVED'
            """)
    int reject(@Param("id") UUID id);
}
