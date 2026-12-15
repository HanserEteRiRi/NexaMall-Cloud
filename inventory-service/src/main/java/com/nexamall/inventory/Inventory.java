package com.nexamall.inventory;

public record Inventory(long shopId, long skuId, int available, int reserved) {
}
