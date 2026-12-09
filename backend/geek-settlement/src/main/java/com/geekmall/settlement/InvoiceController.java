package com.geekmall.settlement;

import com.geekmall.common.api.ApiResponse;
import com.geekmall.common.api.BusinessException;
import com.geekmall.common.security.AuthPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.util.List;

@RestController
@RequestMapping("/api/v1")
class InvoiceController {
    private final InvoiceService invoices;

    InvoiceController(InvoiceService invoices) {
        this.invoices = invoices;
    }

    @GetMapping("/user/invoices/eligibility")
    @PreAuthorize("hasRole('USER')")
    public ApiResponse<List<TradeInvoiceClient.Eligibility>> eligibility(@RequestParam String orderNo,
                                                                         @AuthenticationPrincipal AuthPrincipal p,
                                                                         HttpServletRequest request) {
        if (orderNo.isBlank() || orderNo.length() > 64) throw new BusinessException("ST40011", "无效的订单号");
        return ok(invoices.eligibility(p.userId(), orderNo), request);
    }

    @PostMapping("/user/invoices")
    @PreAuthorize("hasRole('USER')")
    public ApiResponse<InvoiceService.ApplicationView> apply(@Valid @RequestBody Apply body,
                                                             @RequestHeader("X-Idempotency-Key") String idempotencyKey,
                                                             @AuthenticationPrincipal AuthPrincipal p,
                                                             HttpServletRequest request) {
        return ok(invoices.apply(p.userId(), idempotencyKey, body), request);
    }

    @GetMapping("/user/invoices")
    @PreAuthorize("hasRole('USER')")
    public ApiResponse<List<InvoiceService.ApplicationView>> myInvoices(@AuthenticationPrincipal AuthPrincipal p,
                                                                         HttpServletRequest request) {
        return ok(invoices.mine(p.userId()), request);
    }

    @GetMapping("/admin/invoices")
    @PreAuthorize("hasAnyRole('SYSTEM_ADMIN','OPS')")
    public ApiResponse<InvoiceService.Page> adminInvoices(@RequestParam(defaultValue = "1") int page,
                                                           @RequestParam(defaultValue = "20") int size,
                                                           @AuthenticationPrincipal AuthPrincipal p,
                                                           HttpServletRequest request) {
        if (!p.hasPermission("invoice:read:any")) throw new BusinessException("ST40311", "没有发票队列读取权限");
        return ok(invoices.queue(page, size), request);
    }

    private static <T> ApiResponse<T> ok(T value, HttpServletRequest request) {
        return ApiResponse.success(value, String.valueOf(request.getAttribute("requestId")));
    }

    record Apply(@NotBlank @Size(max = 64) String orderNo, @Size(max = 64) String subOrderNo,
                 @NotNull @Positive Long titleId, BigDecimal amount) {}
}
