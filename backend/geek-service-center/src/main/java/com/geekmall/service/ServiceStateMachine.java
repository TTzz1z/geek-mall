package com.geekmall.service;

import com.geekmall.common.api.BusinessException;

import java.util.Map;
import java.util.Set;

/**
 * Strict state-machine transition guards for service sessions and tickets.
 */
final class ServiceStateMachine {
    private static final Map<String, Set<String>> SESSION_TRANSITIONS = Map.of(
            "QUEUED", Set.of("ASSIGNED", "CLOSED"),
            "ASSIGNED", Set.of("ASSIGNED", "ACTIVE", "CLOSED"),
            "ACTIVE", Set.of("ASSIGNED", "ACTIVE", "CLOSED"),
            "CLOSED", Set.of("ASSIGNED", "QUEUED")
    );

    private static final Map<String, Set<String>> TICKET_TRANSITIONS = Map.of(
            "OPEN", Set.of("PROCESSING", "CLOSED"),
            "PROCESSING", Set.of("PROCESSING", "RESOLVED", "CLOSED"),
            "RESOLVED", Set.of("CLOSED", "OPEN"),
            "CLOSED", Set.of("OPEN")
    );

    private ServiceStateMachine() {}

    static void requireSessionTransition(String from, String to) {
        if (!SESSION_TRANSITIONS.getOrDefault(from, Set.of()).contains(to)) {
            throw new BusinessException("SC40901", "会话状态不可从 " + from + " 转换为 " + to);
        }
    }

    static void requireSessionTransferable(String status) {
        if ("CLOSED".equals(status)) {
            throw new BusinessException("SC40901", "已关闭会话不可直接分配或转接，请先重开");
        }
        requireSessionTransition(status, "ASSIGNED");
    }

    static void requireSessionReopenable(String status) {
        if (!"CLOSED".equals(status)) {
            throw new BusinessException("SC40901", "会话当前状态为 " + status + "，不可重开");
        }
    }

    static void requireSessionOpenForChat(String status) {
        if ("CLOSED".equals(status)) {
            throw new BusinessException("SC40901", "会话已关闭，无法发送消息");
        }
        if (!Set.of("QUEUED", "ASSIGNED", "ACTIVE").contains(status)) {
            throw new BusinessException("SC40901", "当前会话状态不允许发送消息: " + status);
        }
    }

    static void requireTicketTransition(String from, String to) {
        if (!TICKET_TRANSITIONS.getOrDefault(from, Set.of()).contains(to)) {
            throw new BusinessException("SC40902", "工单状态不可从 " + from + " 转换为 " + to);
        }
    }
}
