package com.geekmall.aftersale;

import com.geekmall.common.api.ApiResponse;
import com.geekmall.common.security.InternalServiceAccess;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api/v1/internal/aftersales")
class AftersaleInternalController {
    private final AftersaleController aftersales;
    private final String internalKey;

    AftersaleInternalController(AftersaleController aftersales, @Value("${geek.internal-key}") String internalKey) {
        this.aftersales = aftersales;
        this.internalKey = internalKey;
    }

    @PostMapping("/{no}/warehouse-receive")
    @Transactional
    ApiResponse<Map<String, Object>> warehouseReceive(@RequestHeader(value = "X-Internal-Key", required = false) String key,
                                                      @PathVariable String no,
                                                      @Valid @RequestBody WarehouseReceiveRequest body,
                                                      HttpServletRequest r) {
        InternalServiceAccess.require(key, internalKey);
        return ApiResponse.success(aftersales.receiveWarehouse(no, body),
                String.valueOf(r.getAttribute("requestId")));
    }
}
