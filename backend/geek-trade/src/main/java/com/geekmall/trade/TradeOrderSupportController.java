package com.geekmall.trade;

import com.geekmall.common.api.ApiResponse;
import com.geekmall.common.security.InternalServiceAccess;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1/internal/trade")
class TradeOrderSupportController {
    private final TradeOrderSupportService orders;
    private final InternalServiceAccess.Verifier verifier;

    TradeOrderSupportController(TradeOrderSupportService orders, @Value("${geek.internal-key}") String internalKey) {
        this.orders = orders;
        this.verifier = InternalServiceAccess.verifier(internalKey);
    }

    @GetMapping("/orders/{orderNo}/support")
    ApiResponse<TradeOrderSupportService.SupportOrder> support(
            @PathVariable String orderNo, @RequestParam long buyerId,
            @RequestHeader(value = "X-Internal-Key", required = false) String key, HttpServletRequest request) {
        verifier.require(key);
        return ok(orders.support(orderNo, buyerId), request);
    }

    @GetMapping("/orders/{orderNo}/invoice-eligibility")
    ApiResponse<List<TradeOrderSupportService.InvoiceEligibility>> invoiceEligibility(
            @PathVariable String orderNo, @RequestParam long buyerId,
            @RequestHeader(value = "X-Internal-Key", required = false) String key, HttpServletRequest request) {
        verifier.require(key);
        return ok(orders.invoiceEligibility(orderNo, buyerId), request);
    }

    @PostMapping("/invoice-claims")
    ApiResponse<TradeOrderSupportService.InvoiceClaim> invoiceClaim(
            @Valid @RequestBody TradeOrderSupportService.InvoiceClaimRequest body,
            @RequestHeader(value = "X-Internal-Key", required = false) String key, HttpServletRequest request) {
        verifier.require(key);
        return ok(orders.claim(body), request);
    }

    private static <T> ApiResponse<T> ok(T data, HttpServletRequest request) {
        return ApiResponse.success(data, String.valueOf(request.getAttribute("requestId")));
    }
}
