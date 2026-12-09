package com.geekmall.settlement;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.geekmall.common.api.BusinessException;
import com.geekmall.common.security.AuthPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.List;
import java.util.stream.Collectors;

@RestController
@RequestMapping("/api/v1")
class SettlementExportController {
    private static final Logger audit = LoggerFactory.getLogger("audit.settlement.export");
    private static final MediaType CSV = new MediaType("text", "csv", StandardCharsets.UTF_8);
    private static final int MAX_BYTES = 10 * 1024 * 1024;
    private static final String CSV_HEADER = "rowType,schemaVersion,settlementNo,merchantId,periodStart,periodEnd,"
            + "currency,status,source,asOf,revision,income,commission,refund,adjustment,payable,"
            + "lineId,sourceType,sourceId,amount";
    private final ObjectMapper mapper;
    private final SettlementStatementProjection statements;

    SettlementExportController(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.statements = new SettlementStatementProjection(jdbc, Clock.systemUTC());
        this.mapper = mapper;
    }

    @GetMapping("/merchant/settlements/{settlementNo}/export")
    @PreAuthorize("hasRole('MERCHANT')")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ResponseEntity<byte[]> merchantExport(@PathVariable String settlementNo,
                                                  @RequestParam String format,
                                                  @RequestParam(defaultValue = "LIVE") String source,
                                                  @RequestParam(required = false) Long revision,
                                                  @AuthenticationPrincipal AuthPrincipal principal,
                                                  HttpServletRequest request) {
        requirePermission(principal, "settlement:export");
        if (principal.merchantId() == null) throw SettlementStatementProjection.missing();
        return download(settlementNo, principal.merchantId(), format, source, revision, principal, request);
    }

    @GetMapping("/admin/settlements/{settlementNo}/export")
    @PreAuthorize("hasAnyRole('SYSTEM_ADMIN','OPS')")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ResponseEntity<byte[]> adminExport(@PathVariable String settlementNo,
                                               @RequestParam String format,
                                               @RequestParam(defaultValue = "LIVE") String source,
                                               @RequestParam(required = false) Long revision,
                                               @AuthenticationPrincipal AuthPrincipal principal,
                                               HttpServletRequest request) {
        requirePermission(principal, "settlement:export:any");
        return download(settlementNo, null, format, source, revision, principal, request);
    }

    private ResponseEntity<byte[]> download(String no, Long merchant, String format, String source, Long revision,
                                            AuthPrincipal principal, HttpServletRequest request) {
        if (!"csv".equals(format) && !"json".equals(format)) {
            throw new BusinessException("ST40006", "导出格式必须为 csv 或 json");
        }
        if (revision != null && revision <= 0) throw new BusinessException("ST40007", "结算单版本必须为正整数");
        var snapshot = statements.read(no, merchant, SettlementStatementProjection.source(source), revision, true);
        boolean csv = "csv".equals(format);
        byte[] body = csv ? csv(snapshot) : json(snapshot);
        if (body.length > MAX_BYTES) throw SettlementStatementProjection.tooLarge();
        var statement = snapshot.statement();
        String filename = statement.settlementNo().replaceAll("[^a-zA-Z0-9._-]", "_") + "." + format;
        var response = ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(csv ? CSV : MediaType.APPLICATION_JSON)
                .contentLength(body.length)
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(filename).build().toString())
                .body(body);
        audit.info("settlement_export actor={} merchant={} statement={} revision={} format={} requestId={}",
                principal.userId(), statement.merchantId(), logField(statement.settlementNo()), statement.revision(),
                format, logField(String.valueOf(request.getAttribute("requestId"))));
        return response;
    }

    private byte[] json(SettlementStatementProjection.Snapshot snapshot) {
        var s = snapshot.statement();
        var totals = new Totals(money(s.income()), money(s.commission()), money(s.refund()), money(s.adjustment()), money(s.payable()));
        var lines = snapshot.lines().stream().map(line ->
                new ExportLine(line.lineId(), line.sourceType(), line.sourceId(), money(line.amount()))).toList();
        try {
            return mapper.writeValueAsBytes(new Document(1, s.settlementNo(), s.merchantId(),
                    s.periodStart().toString(), s.periodEnd().toString(), "CNY", s.status(), s.source(),
                    snapshot.asOf().toString(), s.revision(), totals, lines));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Cannot serialize settlement export", e);
        }
    }

    private static byte[] csv(SettlementStatementProjection.Snapshot snapshot) {
        var s = snapshot.statement();
        String metadata = row(text(s.settlementNo()), Long.toString(s.merchantId()), s.periodStart().toString(),
                s.periodEnd().toString(), "CNY", text(s.status()), text(s.source()), snapshot.asOf().toString(),
                Long.toString(s.revision()));
        var out = new StringBuilder(CSV_HEADER).append("\r\n");
        out.append("SUMMARY,1,").append(metadata).append(',')
                .append(row(money(s.income()), money(s.commission()), money(s.refund()),
                        money(s.adjustment()), money(s.payable()), "", "", "", "")).append("\r\n");
        for (var line : snapshot.lines()) {
            out.append("LINE,1,").append(metadata).append(",,,,,,")
                    .append(row(Long.toString(line.lineId()), text(line.sourceType()), text(line.sourceId()), money(line.amount())))
                    .append("\r\n");
        }
        return out.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static String row(String... cells) {
        return java.util.Arrays.stream(cells).map(SettlementExportController::quote).collect(Collectors.joining(","));
    }

    private static String quote(String cell) {
        if (cell.indexOf(',') >= 0 || cell.indexOf('"') >= 0 || cell.indexOf('\r') >= 0 || cell.indexOf('\n') >= 0) {
            return '"' + cell.replace("\"", "\"\"") + '"';
        }
        return cell;
    }

    private static String text(String cell) {
        if (cell.isEmpty()) return cell;
        char first = cell.charAt(0);
        if (first == '\t' || first == '\r' || first == '\n') return "'" + cell;
        int start = 0;
        while (start < cell.length()) {
            int cp = cell.codePointAt(start);
            if (!Character.isWhitespace(cp) && !Character.isSpaceChar(cp)) {
                return "=+-@".indexOf(cp) >= 0 ? "'" + cell : cell;
            }
            start += Character.charCount(cp);
        }
        return cell;
    }

    private static String money(BigDecimal amount) {
        return amount.setScale(2).toPlainString();
    }

    private static void requirePermission(AuthPrincipal principal, String permission) {
        if (principal == null || !principal.hasPermission(permission)) {
            throw new BusinessException("ST40301", "没有结算导出权限");
        }
    }

    private static String logField(String value) {
        return value.replaceAll("[\\r\\n\\t]", "_");
    }

    record Document(int schemaVersion, String settlementNo, long merchantId, String periodStart, String periodEnd,
                    String currency, String status, String source, String asOf, long revision, Totals totals,
                    List<ExportLine> lines) {}
    record Totals(String income, String commission, String refund, String adjustment, String payable) {}
    record ExportLine(long lineId, String sourceType, String sourceId, String amount) {}
}
