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
    private final InternalServiceAccess.Verifier verifier;

    AftersaleInternalController(AftersaleController aftersales, @Value("${geek.internal-key}") String internalKey) {
        this.aftersales = aftersales;
        this.verifier = InternalServiceAccess.verifier(internalKey);
    }

    @GetMapping("/lookup")
    ApiResponse<AftersaleController.Lookup> lookup(@RequestHeader(value = "X-Internal-Key", required = false) String key,
                                                    @RequestParam long buyerId,
                                                    @RequestParam(required = false) String orderNo,
                                                    @RequestParam(required = false) String aftersaleNo,
                                                    HttpServletRequest r) {
        verifier.require(key);
        return ApiResponse.success(aftersales.lookup(buyerId, orderNo, aftersaleNo), String.valueOf(r.getAttribute("requestId")));
    }

    @PostMapping("/{no}/outbound-delivered")
    ApiResponse<Map<String, Object>> delivered(@RequestHeader(value = "X-Internal-Key", required = false) String key,
                                                @PathVariable String no,
                                                @Valid @RequestBody AftersaleWorkflow.Delivery body,
                                                HttpServletRequest r) {
        verifier.require(key);
        return ApiResponse.success(aftersales.outboundDelivered(no, body), String.valueOf(r.getAttribute("requestId")));
    }

    @PostMapping("/{no}/warehouse-receive")
    @Transactional
    ApiResponse<Map<String, Object>> warehouseReceive(@RequestHeader(value = "X-Internal-Key", required = false) String key,
                                                      @PathVariable String no,
                                                      @Valid @RequestBody WarehouseReceiveRequest body,
                                                      HttpServletRequest r) {
        verifier.require(key);
        return ApiResponse.success(aftersales.receiveWarehouse(no, body),
                String.valueOf(r.getAttribute("requestId")));
    }
}
