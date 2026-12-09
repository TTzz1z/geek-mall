package com.geekmall.trade;

import com.geekmall.common.api.ApiResponse;
import com.geekmall.common.security.AuthPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1/trade/checkout")
@PreAuthorize("hasRole('USER')")
class CheckoutController {
    private final CheckoutService service;CheckoutController(CheckoutService service){this.service=service;}
    @PostMapping("/preview")
    ApiResponse<CheckoutPayload> preview(@Valid @RequestBody PreviewRequest body,
                                         @AuthenticationPrincipal AuthPrincipal p,
                                         @RequestHeader(value = "X-Analytics-Session-Id", required = false) String session,
                                         HttpServletRequest r) {
        return ok(service.preview(p.userId(), body, session), r);
    }
    @PostMapping("/confirm") ApiResponse<CheckoutPayload> confirm(@Valid @RequestBody ConfirmRequest body,@AuthenticationPrincipal AuthPrincipal p,HttpServletRequest r){return ok(service.confirm(p.userId(),body.checkoutToken()),r);}
    private static<T>ApiResponse<T>ok(T d,HttpServletRequest r){return ApiResponse.success(d,String.valueOf(r.getAttribute("requestId")));}
    record DirectItemRequest(@NotNull Long skuId, @Min(1) int quantity){}
    record AttributionRequest(String aiTurnId, String exposureId) {}
    record PreviewRequest(List<Long> cartItemIds, @NotNull Long addressId, String receiver, String mobile, String regionCode, String addressDetail, String deliveryMethod, Long userCouponId, Integer pointsToUse, String source, @Valid DirectItemRequest directItem, List<@Valid DirectItemRequest> items, AttributionRequest attribution){
        PreviewRequest(List<Long> cartItemIds, Long addressId, String receiver, String mobile, String regionCode,
                       String addressDetail, String deliveryMethod, Long userCouponId, Integer pointsToUse,
                       String source, DirectItemRequest directItem, List<DirectItemRequest> items) {
            this(cartItemIds, addressId, receiver, mobile, regionCode, addressDetail, deliveryMethod,
                    userCouponId, pointsToUse, source, directItem, items, null);
        }
        PreviewRequest(List<Long> cartItemIds, Long addressId, String receiver, String mobile, String regionCode, String addressDetail, String deliveryMethod, Long userCouponId, Integer pointsToUse){
            this(cartItemIds, addressId, receiver, mobile, regionCode, addressDetail, deliveryMethod, userCouponId, pointsToUse, null, null, null);
        }
    }
    record ConfirmRequest(@NotNull String checkoutToken){}
}
