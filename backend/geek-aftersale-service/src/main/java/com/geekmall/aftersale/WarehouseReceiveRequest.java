package com.geekmall.aftersale;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;

import java.util.List;

record WarehouseReceiveRequest(
        @NotBlank String fulfillmentNo,
        @NotNull Long merchantId,
        @NotBlank String orderNo,
        @NotNull Long operatorId,
        @NotEmpty List<@Valid WarehouseReceiveItem> items
) {}
