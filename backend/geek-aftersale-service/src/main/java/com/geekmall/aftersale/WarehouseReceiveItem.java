package com.geekmall.aftersale;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

record WarehouseReceiveItem(
        @NotNull Long orderItemId,
        @NotNull Long skuId,
        @Min(1) int quantity,
        @Min(0) int shippedQty,
        @Min(0) int merchantTotalShippedQty
) {}
