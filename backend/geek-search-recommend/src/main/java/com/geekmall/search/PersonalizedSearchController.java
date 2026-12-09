package com.geekmall.search;

import com.geekmall.common.api.ApiResponse;
import com.geekmall.common.security.AuthPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api/v1/search")
@PreAuthorize("hasRole('USER')")
class PersonalizedSearchController {
    private final PersonalizedSearch search;

    PersonalizedSearchController(PersonalizedSearch search) {
        this.search = search;
    }

    @PostMapping("/personalized")
    ApiResponse<Map<String, Object>> search(@RequestBody PersonalizedSearch.Request query,
            @AuthenticationPrincipal AuthPrincipal principal, HttpServletRequest request, HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        return ApiResponse.success(search.search(query, principal), String.valueOf(request.getAttribute("requestId")));
    }

    @DeleteMapping("/personalization")
    ApiResponse<Void> clear(@AuthenticationPrincipal AuthPrincipal principal, HttpServletRequest request, HttpServletResponse response) {
        search.clear(principal.userId());
        response.setHeader("Cache-Control", "no-store");
        return ApiResponse.success(null, String.valueOf(request.getAttribute("requestId")));
    }
}
