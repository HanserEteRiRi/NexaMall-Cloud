package com.nexamall.inventory;

import java.util.Optional;
import java.util.UUID;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
interface ReservationMapper {

    @Select("""
            SELECT reservation_id, shop_id, sku_id, quantity, status
              FROM inventory_reservation
             WHERE reservation_id = #{id}
            """)
    Optional<Reservation> find(@Param("id") UUID id);
}
