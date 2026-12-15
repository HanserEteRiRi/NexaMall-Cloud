package com.nexamall.inventory;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import org.apache.ibatis.annotations.Mapper;

@Mapper
interface InventoryMapper extends BaseMapper<Inventory> {

    // The primary key has two columns. Single-ID operations cannot identify a stock row.
    default Inventory find(long shopId, long skuId) {
        return selectOne(Wrappers.<Inventory>query()
                .eq("shop_id", shopId)
                .eq("sku_id", skuId));
    }
}
