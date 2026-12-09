package com.geekmall.trade;

import java.util.LinkedHashMap;
import java.util.Map;

record CheckoutAttribution(String previewId, String actorKey, String sessionKey, String aiTurnId, String exposureId) {
    static CheckoutAttribution from(Map<String, Object> row) {
        String previewId = (String) row.get("preview_id");
        if (previewId == null) return null;
        return new CheckoutAttribution(previewId, (String) row.get("actor_key"), (String) row.get("session_key"),
                (String) row.get("ai_turn_id"), (String) row.get("exposure_id"));
    }

    Map<String, Object> eventPayload() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("previewId", previewId);
        payload.put("actorKey", actorKey);
        payload.put("sessionKey", sessionKey);
        payload.put("source", "LIVE");
        if (aiTurnId != null) payload.put("aiTurnId", aiTurnId);
        if (exposureId != null) payload.put("exposureId", exposureId);
        return payload;
    }
}
