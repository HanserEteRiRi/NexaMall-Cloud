package com.nexamall.inventory;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

@Mapper
interface InventoryMapper extends BaseMapper<Inventory> {

    // The primary key has two columns. Single-ID operations cannot identify a stock row.
    default Inventory find(long shopId, long skuId) {
        return selectOne(Wrappers.<Inventory>query()
                .eq("shop_id", shopId)
                .eq("sku_id", skuId));
    }

    @Update("""
            UPDATE inventory
               SET available = available - #{quantity},
                   reserved = reserved + #{quantity}
             WHERE shop_id = #{shopId} AND sku_id = #{skuId}
               AND #{quantity} > 0 AND available >= #{quantity}
            """)
    int reserve(Reservation request);

    @Update("""
            UPDATE inventory SET reserved = reserved - #{quantity}
             WHERE shop_id = #{shopId} AND sku_id = #{skuId} AND reserved >= #{quantity}
            """)
    int confirm(Reservation reservation);

    @Update("""
            UPDATE inventory
               SET available = available + #{quantity},
                   reserved = reserved - #{quantity}
             WHERE shop_id = #{shopId} AND sku_id = #{skuId} AND reserved >= #{quantity}
            """)
    int release(Reservation reservation);

    @Update("""
            UPDATE inventory SET available = available + #{qty}
             WHERE shop_id = #{original.shopId} AND sku_id = #{original.skuId}
            """)
    int restock(@Param("original") Reservation original, @Param("qty") int qty);
}
