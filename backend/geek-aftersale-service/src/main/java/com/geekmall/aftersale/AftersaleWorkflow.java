package com.geekmall.aftersale;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.geekmall.common.api.BusinessException;
import com.geekmall.common.domain.DistributedId;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

import static com.geekmall.aftersale.AftersaleInventoryClient.Operation.*;

@Component
class AftersaleWorkflow {
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    AftersaleWorkflow(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    static boolean applies(Object type) {
        return "EXCHANGE".equals(type) || "REPAIR".equals(type);
    }

    static boolean current(Map<String, Object> row) {
        return applies(row.get("type")) && !Stage.LEGACY_PENDING.name().equals(row.get("workflow_stage"));
    }

    void approved(Map<String, Object> row, String actor, long actorId) {
        if (current(row)) advance(row, Stage.AWAITING_RETURN, actor, actorId, null);
    }

    Map<String, Object> returnLogistics(Map<String, Object> row, String key, String carrierCode, String trackingNo, long buyer) {
        return idempotent(row, "RETURN_LOGISTICS", key, new Logistics(carrierCode, trackingNo), () -> {
            requireStage(row, Stage.AWAITING_RETURN);
            requireShipping(carrierCode, trackingNo);
            jdbc.update("UPDATE aftersale_order SET return_carrier_code=?,return_tracking_no=? WHERE id=?",
                    carrierCode, trackingNo, row.get("id"));
            advance(row, Stage.IN_TRANSIT, "USER", buyer, null);
            return view(row);
        });
    }

    void received(Map<String, Object> row, long operatorId) {
        Stage stage = stage(row);
        if (stage == null || stage == Stage.AWAITING_RETURN) throw conflict();
        if (stage == Stage.IN_TRANSIT) advance(row, Stage.RECEIVED, "WAREHOUSE", operatorId, null);
    }

    Map<String, Object> action(Map<String, Object> row, String key, ActionRequest request, long merchantUser) {
        return idempotent(row, "MERCHANT_ACTION", key, request, () -> {
            switch (request.action()) {
                case INSPECT_ACCEPT -> {
                    requireStage(row, Stage.RECEIVED);
                    if ("EXCHANGE".equals(row.get("type"))) {
                        advance(row, Stage.REPLACEMENT_PENDING, "MERCHANT", merchantUser, request.reason());
                        var now = Instant.now();
                        enqueue(row, RESERVE, now, now.plus(48, ChronoUnit.HOURS));
                    } else {
                        advance(row, Stage.REPAIR_IN_PROGRESS, "MERCHANT", merchantUser, request.reason());
                    }
                }
                case INSPECT_REJECT -> {
                    requireStage(row, Stage.RECEIVED);
                    unresolved(row, merchantUser, request.reason());
                }
                case REPAIR_SUCCEEDED -> {
                    requireStage(row, Stage.REPAIR_IN_PROGRESS);
                    advance(row, Stage.REPAIR_READY, "MERCHANT", merchantUser, request.reason());
                }
                case REPAIR_UNREPAIRABLE -> {
                    requireStage(row, Stage.REPAIR_IN_PROGRESS);
                    unresolved(row, merchantUser, request.reason());
                }
                case SHIP_OUTBOUND -> ship(row, request, merchantUser);
            }
            return view(row);
        });
    }

    private void unresolved(Map<String, Object> row, long operatorId, String reason) {
        if (reason == null || reason.isBlank()) throw new BusinessException("AS40012", "请输入无法处理的原因");
        advance(row, Stage.RETURN_ORIGINAL_READY, "MERCHANT", operatorId, reason);
    }

    private void ship(Map<String, Object> row, ActionRequest request, long operatorId) {
        Stage stage = stage(row);
        if (stage == null || row.get("outbound_tracking_no") != null) throw conflict();
        String outcome = switch (stage) {
            case REPLACEMENT_READY -> "REPLACED";
            case REPAIR_READY -> "REPAIRED";
            case RETURN_ORIGINAL_READY -> "RETURNED_UNRESOLVED";
            default -> throw conflict();
        };
        requireShipping(request.carrierCode(), request.trackingNo());
        jdbc.update("""
                UPDATE aftersale_order SET outbound_carrier_code=?,outbound_tracking_no=?,outbound_outcome=? WHERE id=?
                """, request.carrierCode(), request.trackingNo(), outcome, row.get("id"));
        row.put("outbound_carrier_code", request.carrierCode());
        row.put("outbound_tracking_no", request.trackingNo());
        row.put("outbound_outcome", outcome);
        if (stage == Stage.REPLACEMENT_READY) {
            enqueue(row, DEDUCT, Instant.now(), null);
        } else {
            markShipped(row, "MERCHANT", operatorId);
        }
    }

    void markShipped(Map<String, Object> row, String actor, long operatorId) {
        var now = Timestamp.from(Instant.now().truncatedTo(ChronoUnit.MILLIS));
        jdbc.update("UPDATE aftersale_order SET outbound_shipped_at=? WHERE id=?", now, row.get("id"));
        row.put("outbound_shipped_at", now);
        advance(row, Stage.OUTBOUND_SHIPPED, actor, operatorId, null);
    }

    Map<String, Object> delivered(Map<String, Object> row, Delivery request, Instant now) {
        if (((Number) row.get("merchant_id")).longValue() != request.merchantId()
                || !request.carrierCode().equals(row.get("outbound_carrier_code"))
                || !request.trackingNo().equals(row.get("outbound_tracking_no"))) {
            throw new BusinessException("AS40315", "出库配送归属不匹配");
        }
        Instant deliveredAt = request.deliveredAt().truncatedTo(ChronoUnit.MILLIS);
        Timestamp previous = (Timestamp) row.get("outbound_delivered_at");
        if (previous != null) {
            if (!previous.toInstant().equals(deliveredAt)) throw conflict();
            return view(row);
        }
        if (stage(row) != Stage.OUTBOUND_SHIPPED && stage(row) != Stage.COMPLETED) throw conflict();
        Timestamp shipped = (Timestamp) row.get("outbound_shipped_at");
        if (shipped == null || deliveredAt.isBefore(shipped.toInstant()) || deliveredAt.isAfter(now)) throw conflict();
        Timestamp recorded = Timestamp.from(deliveredAt);
        jdbc.update("UPDATE aftersale_order SET outbound_delivered_at=?,updated_at=CURRENT_TIMESTAMP WHERE id=?",
                recorded, row.get("id"));
        row.put("outbound_delivered_at", recorded);
        return view(row);
    }

    Map<String, Object> confirm(Map<String, Object> row, String key, long buyer) {
        return idempotent(row, "CONFIRM_RECEIPT", key, Map.of(), () -> {
            requireStage(row, Stage.OUTBOUND_SHIPPED);
            complete(row, "USER", buyer);
            return view(row);
        });
    }

    void complete(Map<String, Object> row, String actor, long operatorId) {
        advance(row, Stage.COMPLETED, actor, operatorId, null);
        jdbc.update("UPDATE aftersale_order SET status='COMPLETED' WHERE id=?", row.get("id"));
        row.put("status", "COMPLETED");
    }

    void replacementExpired(Map<String, Object> row, Instant now) {
        advance(row, Stage.RETURN_ORIGINAL_READY, "SYSTEM", 0, "换货库存预占超过48小时");
        enqueue(row, RELEASE, now, null);
    }

    void advance(Map<String, Object> row, Stage target, String actor, long operatorId, String reason) {
        jdbc.update("""
                UPDATE aftersale_order SET workflow_stage=?,workflow_reason=COALESCE(?,workflow_reason),
                    updated_at=CURRENT_TIMESTAMP WHERE id=?
                """, target.name(), reason, row.get("id"));
        jdbc.update("""
                INSERT INTO aftersale_log (id,aftersale_id,from_status,to_status,operator_type,operator_id,reason,created_at)
                VALUES(?,?,?,?,?,?,?,CURRENT_TIMESTAMP)
                """, DistributedId.next(), row.get("id"), row.get("workflow_stage"), target.name(), actor, operatorId, reason);
        row.put("workflow_stage", target.name());
        if (reason != null) row.put("workflow_reason", reason);
    }

    private void enqueue(Map<String, Object> row, AftersaleInventoryClient.Operation operation, Instant now, Instant deadline) {
        jdbc.update("""
                INSERT INTO aftersale_inventory_command(aftersale_id,command_type,next_attempt_at,deadline_at)
                VALUES(?,?,?,?)
                """, row.get("id"), operation.name(), Timestamp.from(now), deadline == null ? null : Timestamp.from(deadline));
    }

    private Map<String, Object> idempotent(Map<String, Object> row, String operation, String key, Object payload,
                                           Supplier<Map<String, Object>> action) {
        if (key == null || key.isBlank() || key.length() > 128) {
            throw new BusinessException("AS40011", "请提供有效的 X-Idempotency-Key");
        }
        String hash;
        try {
            hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        String body = json(payload);
        var replay = jdbc.queryForList("""
                SELECT request_body,response_body FROM aftersale_workflow_request
                WHERE aftersale_id=? AND operation=? AND key_digest=?
                """, row.get("id"), operation, hash);
        if (!replay.isEmpty()) {
            var previous = replay.getFirst();
            if (!Objects.equals(body, previous.get("request_body"))) throw conflict();
            try {
                return mapper.readValue(String.valueOf(previous.get("response_body")),
                        new com.fasterxml.jackson.core.type.TypeReference<>() {});
            } catch (JsonProcessingException e) {
                throw new IllegalStateException(e);
            }
        }
        var result = action.get();
        jdbc.update("""
                INSERT INTO aftersale_workflow_request(aftersale_id,operation,key_digest,request_body,response_body)
                VALUES(?,?,?,?,?)
                """, row.get("id"), operation, hash, body, json(result));
        return result;
    }

    private String json(Object data) {
        try {
            return mapper.writeValueAsString(data);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    static Map<String, Object> view(Map<String, Object> row) {
        var value = new LinkedHashMap<String, Object>();
        value.put("aftersaleNo", row.get("aftersale_no"));
        value.put("status", row.get("status"));
        value.put("workflowStage", row.get("workflow_stage"));
        value.put("workflowReason", row.get("workflow_reason"));
        value.put("returnCarrierCode", row.get("return_carrier_code"));
        value.put("returnTrackingNo", row.get("return_tracking_no"));
        value.put("outboundCarrierCode", row.get("outbound_carrier_code"));
        value.put("outboundTrackingNo", row.get("outbound_tracking_no"));
        value.put("outboundOutcome", row.get("outbound_outcome"));
        value.put("outboundPending", row.get("outbound_tracking_no") != null && row.get("outbound_shipped_at") == null);
        var deliveredAt = (Timestamp) row.get("outbound_delivered_at");
        value.put("outboundDeliveredAt", deliveredAt == null ? null : deliveredAt.toInstant().toString());
        return value;
    }

    private static void requireShipping(String carrier, String tracking) {
        if (carrier == null || carrier.isBlank() || carrier.length() > 64
                || tracking == null || tracking.isBlank() || tracking.length() > 128) {
            throw new BusinessException("AS40012", "请填写承运商和运单号");
        }
    }

    private static void requireStage(Map<String, Object> row, Stage expected) {
        if (stage(row) != expected) throw conflict();
    }

    static Stage stage(Map<String, Object> row) {
        String value = (String) row.get("workflow_stage");
        return value == null ? null : Stage.valueOf(value);
    }

    private static BusinessException conflict() {
        return new BusinessException("AS40913", "当前售后阶段不支持该操作或幂等请求已变更");
    }

    enum Stage {
        AWAITING_RETURN, IN_TRANSIT, RECEIVED, REPLACEMENT_PENDING, REPLACEMENT_READY, REPAIR_IN_PROGRESS,
        REPAIR_READY, RETURN_ORIGINAL_READY, OUTBOUND_SHIPPED, COMPLETED, LEGACY_PENDING
    }
    enum Action { INSPECT_ACCEPT, INSPECT_REJECT, REPAIR_SUCCEEDED, REPAIR_UNREPAIRABLE, SHIP_OUTBOUND }
    record ActionRequest(@NotNull Action action, @Size(max = 500) String reason,
                         @Size(max = 64) String carrierCode, @Size(max = 128) String trackingNo) {}
    record Delivery(@Positive long merchantId, @NotBlank @Size(max = 64) String carrierCode,
                    @NotBlank @Size(max = 128) String trackingNo, @NotNull Instant deliveredAt) {}
    private record Logistics(String carrierCode, String trackingNo) {}
}
