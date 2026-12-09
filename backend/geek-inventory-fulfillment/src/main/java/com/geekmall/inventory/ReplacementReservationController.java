package com.geekmall.inventory;

import com.geekmall.common.api.ApiResponse;
import com.geekmall.common.security.InternalServiceAccess;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import static com.geekmall.inventory.ReplacementReservationService.*;

@RestController
@RequestMapping("/api/v1/internal/inventory/replacement-reservations/{aftersaleNo}")
class ReplacementReservationController {
    private final ReplacementReservationService replacements;
    private final InternalServiceAccess.Verifier internalAccess;

    ReplacementReservationController(ReplacementReservationService replacements,
                                     @Value("${geek.internal-key}") String key) {
        this.replacements = replacements;
        this.internalAccess = InternalServiceAccess.verifier(key);
    }

    @PostMapping
    ApiResponse<Result> reserve(@RequestHeader(value = "X-Internal-Key", required = false) String key,
                               @PathVariable String aftersaleNo, @Valid @RequestBody Scope scope,
                               HttpServletRequest request) {
        internalAccess.require(key);
        return ApiResponse.success(replacements.reserve(aftersaleNo, scope), requestId(request));
    }

    @PostMapping("/deduct")
    ApiResponse<Result> deduct(@RequestHeader(value = "X-Internal-Key", required = false) String key,
                               @PathVariable String aftersaleNo, @Valid @RequestBody Scope scope,
                               HttpServletRequest request) {
        internalAccess.require(key);
        return ApiResponse.success(replacements.deduct(aftersaleNo, scope), requestId(request));
    }

    @PostMapping("/release")
    ApiResponse<Result> release(@RequestHeader(value = "X-Internal-Key", required = false) String key,
                                @PathVariable String aftersaleNo, @Valid @RequestBody Scope scope,
                                HttpServletRequest request) {
        internalAccess.require(key);
        return ApiResponse.success(replacements.release(aftersaleNo, scope), requestId(request));
    }

    private static String requestId(HttpServletRequest request) {
        return String.valueOf(request.getAttribute("requestId"));
    }
}
