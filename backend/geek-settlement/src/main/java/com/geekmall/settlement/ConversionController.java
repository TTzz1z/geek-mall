package com.geekmall.settlement;

import com.geekmall.common.api.ApiResponse;
import com.geekmall.common.web.InternalRestClient;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.time.Duration;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;

@RestController
class ConversionController {
    private final BehavioralConversion conversion;
    private final RestClient marketing;
    private final String internalKey;

    @Autowired
    ConversionController(BehavioralConversion conversion,
                         @Value("${geek.marketing-service-url}") String marketingUrl,
                         @Value("${geek.internal-key}") String internalKey) {
        this(conversion, InternalRestClient.create(marketingUrl, Duration.ofMillis(750)), internalKey);
    }

    ConversionController(BehavioralConversion conversion, RestClient marketing, String internalKey) {
        this.conversion = conversion;
        this.marketing = marketing;
        this.internalKey = internalKey;
    }

    @GetMapping("/api/v1/admin/analytics/conversion")
    @PreAuthorize("hasAnyRole('SYSTEM_ADMIN','OPS')")
    public ApiResponse<Report> conversion(@RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                                          @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
                                          @RequestParam(required = false) String experimentCode,
                                          HttpServletRequest request) {
        var rates = conversion.report(from, to, experimentCode);
        var assignments = assignments(from, to, experimentCode);
        return ApiResponse.success(new Report(rates.asOf(), rates.dataSource(), rates.rows(), rates.diagnostics(),
                assignments), String.valueOf(request.getAttribute("requestId")));
    }

    private Assignments assignments(LocalDate from, LocalDate to, String experimentCode) {
        try {
            var envelope = marketing.get().uri(builder -> {
                builder.path("/api/v1/internal/marketing/assignments/counts")
                        .queryParam("from", from).queryParam("to", to);
                if (experimentCode != null) builder.queryParam("experimentCode", "{experimentCode}");
                return experimentCode == null ? builder.build() : builder.build(experimentCode);
            }).header("X-Internal-Key", internalKey).retrieve().body(AssignmentEnvelope.class);
            if (envelope != null && "0".equals(envelope.code()) && envelope.data() != null) {
                return new Assignments(envelope.data().length == 0 ? "EMPTY" : "LIVE", Arrays.asList(envelope.data()));
            }
        } catch (RestClientException unavailable) {
            // Rates are independently available from Settlement's committed event projection.
        }
        return new Assignments("UNAVAILABLE", List.of());
    }

    record Report(String asOf, String dataSource, List<BehavioralConversion.Row> rows,
                  List<BehavioralConversion.Diagnostic> diagnostics, Assignments assignments) {}
    record Assignments(String dataSource, List<AssignmentCount> rows) {}
    record AssignmentEnvelope(String code, AssignmentCount[] data) {}
    record AssignmentCount(String date, String experimentCode, String variantCode, long assignmentCount) {}
}
