package com.geekmall.service;

import com.geekmall.common.api.BusinessException;
import com.geekmall.common.security.AuthPrincipal;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Objects;

@Component
class ChatAccess {
    private final JdbcTemplate jdbc;

    ChatAccess(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    Map<String, Object> session(String no, boolean lock) {
        var rows = jdbc.queryForList("SELECT * FROM service_session WHERE session_no=?" + (lock ? " FOR UPDATE" : ""), no);
        if (rows.isEmpty()) throw new BusinessException("SC40401", "会话不存在");
        return rows.getFirst();
    }

    void require(Map<String, Object> session, AuthPrincipal principal) {
        if (admin(principal)) return;
        if (customer(principal) && ((Number) session.get("user_id")).longValue() == principal.userId()) return;
        if (agent(principal) && session.get("agent_id") != null) {
            var owners = jdbc.queryForList("""
                    SELECT a.user_id FROM service_session s JOIN service_agent a ON a.id=s.agent_id
                    WHERE s.id=? AND s.agent_id=?
                    """, Long.class, session.get("id"), session.get("agent_id"));
            if (owners.size() == 1 && Objects.equals(owners.getFirst(), principal.userId())) return;
        }
        throw new BusinessException("SC40301", "无权访问该会话");
    }

    void audit(String action, AuthPrincipal principal, String sessionNo, Long buyerId, Object requestId) {
        jdbc.update("""
                INSERT INTO service_access_audit(action,operator_id,resource_ref,buyer_id,request_id,created_at)
                VALUES(?,?,?,?,?,CURRENT_TIMESTAMP)
                """, action, principal.userId(), sessionNo, buyerId, String.valueOf(requestId));
    }

    static boolean customer(AuthPrincipal principal) {
        return principal != null && "USER".equals(principal.audience()) && principal.hasRole("USER");
    }

    static boolean admin(AuthPrincipal principal) {
        return principal != null && "BACKOFFICE".equals(principal.audience()) && principal.hasRole("SYSTEM_ADMIN");
    }

    static boolean agent(AuthPrincipal principal) {
        return principal != null && "BACKOFFICE".equals(principal.audience()) && principal.hasRole("CS_AGENT");
    }
}
