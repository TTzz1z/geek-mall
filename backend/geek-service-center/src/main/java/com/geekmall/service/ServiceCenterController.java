package com.geekmall.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.geekmall.common.api.ApiResponse;
import com.geekmall.common.api.BusinessException;
import com.geekmall.common.domain.DistributedId;
import com.geekmall.common.security.AuthPrincipal;
import com.geekmall.common.security.InternalServiceAccess;
import com.geekmall.common.security.TenantContext;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;

@RestController
@RequestMapping("/api/v1")
class ServiceCenterController {
    private static final Map<String, String> NOTIFICATION_AFTERSALE_STAGES = Map.of(
            "AFTERSALE_APPLIED", "APPLIED",
            "AFTERSALE_APPROVED", "APPROVED",
            "AFTERSALE_REJECTED", "REJECTED",
            "AFTERSALE_RETURNING", "RETURNING",
            "AFTERSALE_RECEIVED", "RECEIVED",
            "AFTERSALE_REFUNDING", "REFUNDING",
            "AFTERSALE_COMPLETED", "COMPLETED"
    );

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final TransactionTemplate tx;
    private final ServiceSlaService slaService;
    private final OrderAftersaleLookupClient lookupClient;
    private final String internalKey;
    private final ChatAccess chatAccess;
    private final ChatFanout chatFanout;

    @Autowired
    ServiceCenterController(JdbcTemplate jdbc, ObjectMapper mapper,
                            PlatformTransactionManager txManager,
                            ServiceSlaService slaService,
                            OrderAftersaleLookupClient lookupClient,
                            @Value("${geek.internal-key}") String internalKey, ChatAccess chatAccess,
                            ChatFanout chatFanout) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.tx = new TransactionTemplate(txManager);
        this.slaService = slaService;
        this.lookupClient = lookupClient;
        this.internalKey = internalKey;
        this.chatAccess = chatAccess;
        this.chatFanout = chatFanout;
    }

    ServiceCenterController(JdbcTemplate jdbc, ObjectMapper mapper, PlatformTransactionManager txManager,
                            ServiceSlaService slaService, OrderAftersaleLookupClient lookupClient, String internalKey) {
        this(jdbc, mapper, txManager, slaService, lookupClient, internalKey, new ChatAccess(jdbc), null);
    }

    ServiceCenterController(JdbcTemplate jdbc, ObjectMapper mapper, String internalKey) {
        this(jdbc, mapper,
                new DataSourceTransactionManager(Objects.requireNonNull(jdbc.getDataSource())),
                new ServiceSlaService(jdbc, new DataSourceTransactionManager(Objects.requireNonNull(jdbc.getDataSource()))),
                new OrderAftersaleLookupClient("", "", internalKey),
                internalKey);
    }

    @PostMapping("/service/sessions")
    @PreAuthorize("hasRole('USER')")
    ApiResponse<Map<String, Object>> openSession(@RequestBody(required = false) OpenSession body,
                                                 @RequestHeader(value = "X-Idempotency-Key", required = false) String idempHeader,
                                                 @AuthenticationPrincipal AuthPrincipal p,
                                                 HttpServletRequest r) {
        if (!ChatAccess.customer(p)) throw new BusinessException("SC40301", "无权创建会话");
        String idempKey = firstNonBlank(idempHeader, body == null ? null : body.idempotencyKey());
        String no = tx.execute(status -> {
            if (idempKey != null) {
                var existing = jdbc.queryForList(
                        "SELECT session_no FROM service_session WHERE user_id=? AND idempotency_key=? FOR UPDATE",
                        p.userId(), idempKey);
                if (!existing.isEmpty()) {
                    return String.valueOf(existing.getFirst().get("session_no"));
                }
            }
            long skillId = body != null && body.skillGroupId() != null ? body.skillGroupId() : 91001L;
            lockSkillGroup(skillId);

            long id = DistributedId.next();
            String sessionNo = "SS" + id;
            Instant now = Instant.now();
            Timestamp nowTs = Timestamp.from(now);
            Long agentId = reserveAgent(skillId, null);
            String sessionStatus = agentId == null ? "QUEUED" : "ASSIGNED";
            int queue = agentId == null ? nextQueue(skillId) : 0;
            String orderNo = body == null ? null : trimToNull(body.orderNo());
            String aftersaleNo = body == null ? null : trimToNull(body.aftersaleNo());

            Map<String, Object> ctx = new LinkedHashMap<>();
            ctx.put("source", body == null ? "APP" : Optional.ofNullable(body.source()).orElse("APP"));
            if (orderNo != null) ctx.put("orderNo", orderNo);
            if (aftersaleNo != null) ctx.put("aftersaleNo", aftersaleNo);

            try {
                jdbc.update("""
                        INSERT INTO service_session
                          (id,session_no,user_id,agent_id,skill_group_id,order_no,aftersale_no,status,queue_position,
                           reopen_count,idempotency_key,context_json,created_at,assigned_at,updated_at)
                        VALUES(?,?,?,?,?,?,?,?,?,0,?,?,?,?,?)
                        """, id, sessionNo, p.userId(), agentId, skillId, orderNo, aftersaleNo, sessionStatus, queue,
                        idempKey, json(ctx), nowTs, agentId == null ? null : nowTs, nowTs);
            } catch (DuplicateKeyException e) {
                if (idempKey != null) {
                    var existing = jdbc.queryForList(
                            "SELECT session_no FROM service_session WHERE user_id=? AND idempotency_key=?",
                            p.userId(), idempKey);
                    if (!existing.isEmpty()) {
                        if (agentId != null) {
                            releaseAgentSlot(agentId);
                        }
                        return String.valueOf(existing.getFirst().get("session_no"));
                    }
                }
                throw e;
            }
            if (agentId != null) {
                appendMessage(id, sessionNo, "SYSTEM", 0, "TEXT", "客服已接入，会话编号 " + sessionNo);
            } else {
                appendMessage(id, sessionNo, "SYSTEM", 0, "TEXT", "当前坐席忙，已进入排队队列，第 " + queue + " 位");
            }
            return sessionNo;
        });
        return ok(sessionDetail(chatAccess.session(no, false)), r);
    }

    @GetMapping("/service/sessions/{sessionNo}")
    @PreAuthorize("hasAnyRole('USER','SYSTEM_ADMIN','CS_AGENT')")
    ApiResponse<Map<String, Object>> session(@PathVariable String sessionNo,
                                             @AuthenticationPrincipal AuthPrincipal p,
                                             HttpServletRequest r) {
        Map<String, Object> session = chatAccess.session(sessionNo, false);
        chatAccess.require(session, p);
        return ok(sessionDetail(session), r);
    }

    @GetMapping("/service/sessions/{sessionNo}/messages")
    @PreAuthorize("hasAnyRole('USER','SYSTEM_ADMIN','CS_AGENT')")
    ApiResponse<List<ChatEvent.Message>> messages(@PathVariable String sessionNo,
                                                   @RequestParam(required = false) Long afterMessageId,
                                                   @AuthenticationPrincipal AuthPrincipal p,
                                                   HttpServletRequest r) {
        return ok(tx.execute(status -> {
            Map<String, Object> session = chatAccess.session(sessionNo, true);
            chatAccess.require(session, p);
            if (ChatAccess.admin(p)) chatAccess.audit("CHAT_HISTORY", p, sessionNo, null, r.getAttribute("requestId"));
            Object sid = session.get("id");
            long cursor = 0;
            if (afterMessageId != null) {
                var positions = jdbc.queryForList("SELECT message_seq FROM service_message WHERE session_id=? AND id=?",
                        Long.class, sid, afterMessageId);
                if (positions.isEmpty()) throw new BusinessException("SC40004", "无效的消息游标");
                cursor = positions.getFirst();
            }
            return jdbc.query("""
                    SELECT id, sender_type, sender_id, content_type, content, sent_at
                    FROM service_message WHERE session_id=? AND message_seq>? ORDER BY message_seq
                    """, (rs, i) -> new ChatEvent.Message(rs.getString("id"), rs.getString("sender_type"),
                    rs.getLong("sender_id"), rs.getString("content_type"), rs.getString("content"),
                    rs.getTimestamp("sent_at").toInstant()), sid, cursor);
        }), r);
    }

    @PostMapping("/service/sessions/{sessionNo}/messages")
    @PreAuthorize("hasAnyRole('USER','SYSTEM_ADMIN','CS_AGENT')")
    ApiResponse<Map<String, Object>> send(@PathVariable String sessionNo,
                                         @Valid @RequestBody ChatBody body,
                                         @RequestHeader(value = "X-Idempotency-Key", required = false) String key,
                                         @AuthenticationPrincipal AuthPrincipal p,
                                         HttpServletRequest r) {
        if (key != null && (key.isBlank() || key.length() > 128)) {
            throw new BusinessException("SC40004", "无效的幂等键");
        }
        String keyDigest = key == null ? null : digest(key);
        return ok(tx.execute(status -> {
            Map<String, Object> session = chatAccess.session(sessionNo, true);
            chatAccess.require(session, p);
            String current = String.valueOf(session.get("status"));
            ServiceStateMachine.requireSessionOpenForChat(current);
            long sid = ((Number) session.get("id")).longValue();
            String senderType = ChatAccess.customer(p) ? "USER" : "AGENT";
            if (keyDigest != null) {
                var replay = jdbc.queryForList("""
                        SELECT m.id, m.content, r.session_status FROM service_message_request r
                        JOIN service_message m ON m.id=r.message_id
                        WHERE r.session_id=? AND r.sender_type=? AND r.sender_id=? AND r.key_digest=?
                        """, sid, senderType, p.userId(), keyDigest);
                if (!replay.isEmpty()) {
                    var original = replay.getFirst();
                    if (!body.content().equals(original.get("content"))) {
                        throw new BusinessException("SC40905", "幂等键已用于不同的消息");
                    }
                    return sent(sessionNo, String.valueOf(original.get("id")), String.valueOf(original.get("session_status")));
                }
            }
            String messageId = appendMessage(sid, sessionNo, senderType, p.userId(), "TEXT", body.content());
            String next = "ASSIGNED".equals(current) ? "ACTIVE" : current;
            jdbc.update("UPDATE service_session SET status=?, updated_at=CURRENT_TIMESTAMP WHERE id=?", next, sid);
            if (keyDigest != null) {
                jdbc.update("""
                        INSERT INTO service_message_request(session_id,sender_type,sender_id,key_digest,message_id,session_status)
                        VALUES(?,?,?,?,?,?)
                        """, sid, senderType, p.userId(), keyDigest, Long.parseLong(messageId), next);
            }
            return sent(sessionNo, messageId, next);
        }), r);
    }

    private static Map<String, Object> sent(String sessionNo, String id, String status) {
        return Map.of("sessionNo", sessionNo, "status", "SENT", "sessionStatus", status, "messageId", id);
    }

    private static String digest(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    @PostMapping({"/service/sessions/{sessionNo}/assign", "/admin/service/sessions/{sessionNo}/assign"})
    @PreAuthorize("hasAnyRole('SYSTEM_ADMIN','CS_AGENT')")
    ApiResponse<Map<String, Object>> assignSession(@PathVariable String sessionNo,
                                                   @RequestParam(required = false) Long agentId,
                                                   @RequestParam(required = false) String idempotencyKey,
                                                   @RequestHeader(value = "X-Idempotency-Key", required = false) String idempHeader,
                                                   @AuthenticationPrincipal AuthPrincipal p,
                                                   HttpServletRequest r) {
        String key = firstNonBlank(idempHeader, idempotencyKey);
        tx.executeWithoutResult(status -> {
            Map<String, Object> session = chatAccess.session(sessionNo, true);
            Long oldAgentId = asLong(session.get("agent_id"));
            long skillId = ((Number) session.get("skill_group_id")).longValue();
            if (!ChatAccess.admin(p)) {
                if (oldAgentId != null) {
                    chatAccess.require(session, p);
                } else {
                    if (!ChatAccess.agent(p) || !"QUEUED".equals(session.get("status"))) {
                        throw new BusinessException("SC40301", "无权认领该会话");
                    }
                    Long ownAgent = jdbc.queryForList(
                            "SELECT id FROM service_agent WHERE user_id=? AND skill_group_id=?", Long.class,
                            p.userId(), skillId).stream().findFirst().orElse(null);
                    if (ownAgent == null || (agentId != null && !ownAgent.equals(agentId))) {
                        throw new BusinessException("SC40301", "只能认领本技能组会话");
                    }
                    claimLockedSession(session, sessionNo, ownAgent, skillId, p.userId(), key);
                    return;
                }
            }
            if (hasIdempotencyRecord("SESSION", sessionNo, "ASSIGN", key)) {
                return;
            }
            String current = String.valueOf(session.get("status"));
            ServiceStateMachine.requireSessionTransferable(current);
            if (oldAgentId != null && ("ASSIGNED".equals(current) || "ACTIVE".equals(current))) {
                if (agentId == null || Objects.equals(oldAgentId, agentId)) {
                    recordIdempotency("SESSION", sessionNo, "ASSIGN", key, current);
                    return;
                }
                transferLockedSession(session, sessionNo, oldAgentId, agentId, p);
                recordIdempotency("SESSION", sessionNo, "ASSIGN", key, "ASSIGNED");
                return;
            }

            Long targetId = agentId != null ? reserveSpecificAgent(agentId) : reserveAgent(skillId, null);
            if (targetId == null) {
                throw new BusinessException("SC40903", "坐席当前暂无空闲接待名额");
            }
            jdbc.update("""
                    UPDATE service_session
                    SET agent_id=?, status='ASSIGNED', queue_position=0, assigned_at=CURRENT_TIMESTAMP, updated_at=CURRENT_TIMESTAMP
                    WHERE id=?
                    """, targetId, session.get("id"));
            appendMessage(((Number) session.get("id")).longValue(), sessionNo, "SYSTEM", p.userId(), "TEXT", "会话已分配至坐席 " + targetId);
            recordIdempotency("SESSION", sessionNo, "ASSIGN", key, "ASSIGNED");
        });
        return ok(sessionDetail(chatAccess.session(sessionNo, false)), r);
    }

    @PostMapping("/service/sessions/{sessionNo}/transfer")
    @PreAuthorize("hasAnyRole('SYSTEM_ADMIN','CS_AGENT')")
    ApiResponse<Map<String, Object>> transfer(@PathVariable String sessionNo,
                                              @RequestParam long targetAgentId,
                                              @RequestParam(required = false) String idempotencyKey,
                                              @RequestHeader(value = "X-Idempotency-Key", required = false) String idempHeader,
                                              @AuthenticationPrincipal AuthPrincipal p,
                                              HttpServletRequest r) {
        String key = firstNonBlank(idempHeader, idempotencyKey);
        tx.executeWithoutResult(status -> {
            Map<String, Object> session = chatAccess.session(sessionNo, true);
            chatAccess.require(session, p);
            if (hasIdempotencyRecord("SESSION", sessionNo, "TRANSFER", key)) {
                return;
            }
            String current = String.valueOf(session.get("status"));
            ServiceStateMachine.requireSessionTransferable(current);
            Long oldAgentId = asLong(session.get("agent_id"));
            if (oldAgentId != null && oldAgentId == targetAgentId && ("ASSIGNED".equals(current) || "ACTIVE".equals(current))) {
                recordIdempotency("SESSION", sessionNo, "TRANSFER", key, current);
                return;
            }
            transferLockedSession(session, sessionNo, oldAgentId, targetAgentId, p);
            recordIdempotency("SESSION", sessionNo, "TRANSFER", key, "ASSIGNED");
        });
        return ok(sessionDetail(chatAccess.session(sessionNo, false)), r);
    }

    @PostMapping({"/service/sessions/{sessionNo}/close", "/admin/service/sessions/{sessionNo}/close"})
    @PreAuthorize("hasAnyRole('USER','SYSTEM_ADMIN','CS_AGENT')")
    ApiResponse<Map<String, Object>> close(@PathVariable String sessionNo,
                                           @RequestParam(required = false) String idempotencyKey,
                                           @RequestHeader(value = "X-Idempotency-Key", required = false) String idempHeader,
                                           @AuthenticationPrincipal AuthPrincipal p,
                                           HttpServletRequest r) {
        String key = firstNonBlank(idempHeader, idempotencyKey);
        tx.executeWithoutResult(status -> {
            Map<String, Object> session = chatAccess.session(sessionNo, true);
            chatAccess.require(session, p);
            String current = String.valueOf(session.get("status"));
            if ("CLOSED".equals(current) || hasIdempotencyRecord("SESSION", sessionNo, "CLOSE", key)) {
                recordIdempotency("SESSION", sessionNo, "CLOSE", key, "CLOSED");
                return;
            }
            ServiceStateMachine.requireSessionTransition(current, "CLOSED");
            Long agentId = asLong(session.get("agent_id"));
            if (agentId != null && ("ASSIGNED".equals(current) || "ACTIVE".equals(current))) {
                releaseAgentSlot(agentId);
            }
            jdbc.update("""
                    UPDATE service_session
                    SET status='CLOSED', queue_position=0, closed_at=CURRENT_TIMESTAMP, updated_at=CURRENT_TIMESTAMP
                    WHERE id=? AND status <> 'CLOSED'
                    """, session.get("id"));
            appendMessage(((Number) session.get("id")).longValue(), sessionNo, "SYSTEM", p.userId(), "TEXT", "会话已关闭");
            recordIdempotency("SESSION", sessionNo, "CLOSE", key, "CLOSED");
        });
        return ok(sessionDetail(chatAccess.session(sessionNo, false)), r);
    }

    @PostMapping({"/service/sessions/{sessionNo}/reopen", "/admin/service/sessions/{sessionNo}/reopen"})
    @PreAuthorize("hasAnyRole('USER','SYSTEM_ADMIN','CS_AGENT')")
    ApiResponse<Map<String, Object>> reopenSession(@PathVariable String sessionNo,
                                                   @RequestParam(required = false) String idempotencyKey,
                                                   @RequestHeader(value = "X-Idempotency-Key", required = false) String idempHeader,
                                                   @AuthenticationPrincipal AuthPrincipal p,
                                                   HttpServletRequest r) {
        String key = firstNonBlank(idempHeader, idempotencyKey);
        tx.executeWithoutResult(status -> {
            Map<String, Object> session = chatAccess.session(sessionNo, true);
            chatAccess.require(session, p);
            if (hasIdempotencyRecord("SESSION", sessionNo, "REOPEN", key)) {
                return;
            }
            String current = String.valueOf(session.get("status"));
            if (!"CLOSED".equals(current)) {
                throw new BusinessException("SC40901", "会话当前状态为 " + current + "，不可重开");
            }
            long skillId = ((Number) session.get("skill_group_id")).longValue();
            lockSkillGroup(skillId);
            Long preferredAgent = asLong(session.get("agent_id"));
            Long reservedAgent = reserveAgent(skillId, preferredAgent);
            String newStatus = reservedAgent == null ? "QUEUED" : "ASSIGNED";
            ServiceStateMachine.requireSessionTransition(current, newStatus);
            int queuePos = reservedAgent == null ? nextQueue(skillId) : 0;

            jdbc.update("""
                    UPDATE service_session
                    SET status=?, agent_id=?, queue_position=?, closed_at=NULL, reopen_count=reopen_count + 1,
                        assigned_at=CASE WHEN ? IS NOT NULL THEN CURRENT_TIMESTAMP ELSE assigned_at END,
                        updated_at=CURRENT_TIMESTAMP
                    WHERE id=?
                    """, newStatus, reservedAgent, queuePos, reservedAgent, session.get("id"));
            String msg = reservedAgent == null
                    ? "会话已重开，当前排队第 " + queuePos + " 位"
                    : "会话已重开，客服坐席 " + reservedAgent + " 已接入";
            appendMessage(((Number) session.get("id")).longValue(), sessionNo, "SYSTEM", p.userId(), "TEXT", msg);
            recordIdempotency("SESSION", sessionNo, "REOPEN", key, newStatus);
        });
        return ok(sessionDetail(chatAccess.session(sessionNo, false)), r);
    }

    @PostMapping("/service/tickets")
    @PreAuthorize("hasRole('USER')")
    ApiResponse<Map<String, Object>> createTicket(@Valid @RequestBody TicketBody body,
                                                  @RequestHeader(value = "X-Idempotency-Key", required = false) String idempHeader,
                                                  @AuthenticationPrincipal AuthPrincipal p,
                                                  HttpServletRequest r) {
        String idempKey = firstNonBlank(idempHeader, body.idempotencyKey());
        String no = tx.execute(status -> {
            if (idempKey != null) {
                var existing = jdbc.queryForList(
                        "SELECT ticket_no FROM service_ticket WHERE user_id=? AND idempotency_key=? FOR UPDATE",
                        p.userId(), idempKey);
                if (!existing.isEmpty()) {
                    return String.valueOf(existing.getFirst().get("ticket_no"));
                }
            }
            long id = DistributedId.next();
            String ticketNo = "TK" + id;
            Instant now = Instant.now();
            Instant due = TicketSla.dueAt(body.priority(), now);
            String orderNo = trimToNull(body.orderNo());
            String aftersaleNo = trimToNull(body.aftersaleNo());
            try {
                jdbc.update("""
                        INSERT INTO service_ticket
                          (id,ticket_no,user_id,merchant_id,order_no,aftersale_no,category,priority,status,reopen_count,
                           title,content,sla_due_at,sla_breached,idempotency_key,created_at,updated_at)
                        VALUES(?,?,?,?,?,?,?,?,'OPEN',0,?,?,?,0,?,?,?)
                        """, id, ticketNo, p.userId(), body.merchantId(), orderNo, aftersaleNo, body.category(),
                        body.priority() == null ? "NORMAL" : body.priority(),
                        body.title(), body.content(), Timestamp.from(due), idempKey, Timestamp.from(now), Timestamp.from(now));
            } catch (DuplicateKeyException e) {
                if (idempKey != null) {
                    var existing = jdbc.queryForList(
                            "SELECT ticket_no FROM service_ticket WHERE user_id=? AND idempotency_key=?",
                            p.userId(), idempKey);
                    if (!existing.isEmpty()) {
                        return String.valueOf(existing.getFirst().get("ticket_no"));
                    }
                }
                throw e;
            }
            logTicket(id, "CREATE", p.userId(), "用户创建工单");
            return ticketNo;
        });
        return ok(ticketDetail(no, p.userId(), false), r);
    }

    @GetMapping({"/service/tickets/{ticketNo}", "/admin/service/tickets/{ticketNo}"})
    @PreAuthorize("hasAnyRole('USER','SYSTEM_ADMIN','CS_AGENT','MERCHANT','OPS')")
    ApiResponse<Map<String, Object>> ticket(@PathVariable String ticketNo,
                                            @AuthenticationPrincipal AuthPrincipal p,
                                            HttpServletRequest r) {
        boolean staff = isStaff(p) || p.hasRole("OPS");
        return ok(ticketDetail(ticketNo, p.userId(), staff), r);
    }

    @PostMapping("/admin/service/tickets/{ticketNo}/assign")
    @PreAuthorize("hasAnyRole('SYSTEM_ADMIN','CS_AGENT')")
    ApiResponse<Map<String, Object>> assign(@PathVariable String ticketNo,
                                            @RequestParam long assigneeId,
                                            @RequestParam(required = false) String idempotencyKey,
                                            @RequestHeader(value = "X-Idempotency-Key", required = false) String idempHeader,
                                            @AuthenticationPrincipal AuthPrincipal p,
                                            HttpServletRequest r) {
        String key = firstNonBlank(idempHeader, idempotencyKey);
        tx.executeWithoutResult(status -> {
            Map<String, Object> t = loadTicketForUpdate(ticketNo);
            if (hasIdempotencyRecord("TICKET", ticketNo, "ASSIGN", key)) {
                return;
            }
            String current = String.valueOf(t.get("status"));
            Long currentAssignee = asLong(t.get("assignee_id"));
            if ("PROCESSING".equals(current) && Objects.equals(currentAssignee, assigneeId)) {
                recordIdempotency("TICKET", ticketNo, "ASSIGN", key, "PROCESSING");
                return;
            }
            ServiceStateMachine.requireTicketTransition(current, "PROCESSING");
            long ticketId = ((Number) t.get("id")).longValue();
            jdbc.update("UPDATE service_ticket SET assignee_id=?, status='PROCESSING', updated_at=CURRENT_TIMESTAMP WHERE id=?",
                    assigneeId, ticketId);
            String action = "PROCESSING".equals(current) ? "TRANSFER" : "ASSIGN";
            logTicket(ticketId, action, p.userId(), "分配给 " + assigneeId);
            slaService.syncTicketStatus(ticketId, "PROCESSING", Instant.now());
            recordIdempotency("TICKET", ticketNo, "ASSIGN", key, "PROCESSING");
        });
        return ok(ticketDetail(ticketNo, 0, true), r);
    }

    @PostMapping("/admin/service/tickets/{ticketNo}/transfer")
    @PreAuthorize("hasAnyRole('SYSTEM_ADMIN','CS_AGENT')")
    ApiResponse<Map<String, Object>> transferTicket(@PathVariable String ticketNo,
                                                    @RequestParam long targetAssigneeId,
                                                    @RequestParam(required = false) String idempotencyKey,
                                                    @RequestHeader(value = "X-Idempotency-Key", required = false) String idempHeader,
                                                    @AuthenticationPrincipal AuthPrincipal p,
                                                    HttpServletRequest r) {
        String key = firstNonBlank(idempHeader, idempotencyKey);
        tx.executeWithoutResult(status -> {
            Map<String, Object> t = loadTicketForUpdate(ticketNo);
            if (hasIdempotencyRecord("TICKET", ticketNo, "TRANSFER", key)) {
                return;
            }
            String current = String.valueOf(t.get("status"));
            if (!"PROCESSING".equals(current)) {
                throw new BusinessException("SC40902", "仅处理中工单可转派，当前状态: " + current);
            }
            Long currentAssignee = asLong(t.get("assignee_id"));
            if (Objects.equals(currentAssignee, targetAssigneeId)) {
                recordIdempotency("TICKET", ticketNo, "TRANSFER", key, "PROCESSING");
                return;
            }
            long ticketId = ((Number) t.get("id")).longValue();
            jdbc.update("UPDATE service_ticket SET assignee_id=?, updated_at=CURRENT_TIMESTAMP WHERE id=?",
                    targetAssigneeId, ticketId);
            logTicket(ticketId, "TRANSFER", p.userId(), "转派给 " + targetAssigneeId);
            recordIdempotency("TICKET", ticketNo, "TRANSFER", key, "PROCESSING");
        });
        return ok(ticketDetail(ticketNo, 0, true), r);
    }

    @PostMapping("/admin/service/tickets/{ticketNo}/resolve")
    @PreAuthorize("hasAnyRole('SYSTEM_ADMIN','CS_AGENT')")
    ApiResponse<Map<String, Object>> resolve(@PathVariable String ticketNo,
                                             @RequestParam @NotBlank String remark,
                                             @RequestParam(required = false) String idempotencyKey,
                                             @RequestHeader(value = "X-Idempotency-Key", required = false) String idempHeader,
                                             @AuthenticationPrincipal AuthPrincipal p,
                                             HttpServletRequest r) {
        String key = firstNonBlank(idempHeader, idempotencyKey);
        tx.executeWithoutResult(status -> {
            Map<String, Object> t = loadTicketForUpdate(ticketNo);
            String current = String.valueOf(t.get("status"));
            if ("RESOLVED".equals(current) || hasIdempotencyRecord("TICKET", ticketNo, "RESOLVE", key)) {
                recordIdempotency("TICKET", ticketNo, "RESOLVE", key, current);
                return;
            }
            ServiceStateMachine.requireTicketTransition(current, "RESOLVED");
            long ticketId = ((Number) t.get("id")).longValue();
            Instant now = Instant.now();
            jdbc.update("UPDATE service_ticket SET status='RESOLVED', resolved_at=CURRENT_TIMESTAMP, updated_at=CURRENT_TIMESTAMP WHERE id=?",
                    ticketId);
            logTicket(ticketId, "RESOLVE", p.userId(), remark);
            slaService.markResolvedIfBreached(ticketId, "RESOLVED", now);
            recordIdempotency("TICKET", ticketNo, "RESOLVE", key, "RESOLVED");
        });
        return ok(ticketDetail(ticketNo, 0, true), r);
    }

    @PostMapping({"/service/tickets/{ticketNo}/close", "/admin/service/tickets/{ticketNo}/close"})
    @PreAuthorize("hasAnyRole('USER','SYSTEM_ADMIN','CS_AGENT')")
    ApiResponse<Map<String, Object>> closeTicket(@PathVariable String ticketNo,
                                                 @RequestParam(required = false) String remark,
                                                 @RequestParam(required = false) String idempotencyKey,
                                                 @RequestHeader(value = "X-Idempotency-Key", required = false) String idempHeader,
                                                 @AuthenticationPrincipal AuthPrincipal p,
                                                 HttpServletRequest r) {
        boolean staff = isStaff(p);
        String key = firstNonBlank(idempHeader, idempotencyKey);
        tx.executeWithoutResult(status -> {
            Map<String, Object> t = loadTicketForUpdate(ticketNo);
            if (!staff && ((Number) t.get("user_id")).longValue() != p.userId()) {
                throw new BusinessException("SC40303", "无权关闭该工单");
            }
            String current = String.valueOf(t.get("status"));
            if ("CLOSED".equals(current) || hasIdempotencyRecord("TICKET", ticketNo, "CLOSE", key)) {
                recordIdempotency("TICKET", ticketNo, "CLOSE", key, "CLOSED");
                return;
            }
            ServiceStateMachine.requireTicketTransition(current, "CLOSED");
            long ticketId = ((Number) t.get("id")).longValue();
            Instant now = Instant.now();
            jdbc.update("""
                    UPDATE service_ticket
                    SET status='CLOSED', closed_at=CURRENT_TIMESTAMP, resolved_at=COALESCE(resolved_at, CURRENT_TIMESTAMP),
                        updated_at=CURRENT_TIMESTAMP
                    WHERE id=?
                    """, ticketId);
            logTicket(ticketId, "CLOSE", p.userId(), firstNonBlank(remark, "关闭工单"));
            slaService.markResolvedIfBreached(ticketId, "CLOSED", now);
            recordIdempotency("TICKET", ticketNo, "CLOSE", key, "CLOSED");
        });
        return ok(ticketDetail(ticketNo, p.userId(), staff), r);
    }

    @PostMapping({"/service/tickets/{ticketNo}/reopen", "/admin/service/tickets/{ticketNo}/reopen"})
    @PreAuthorize("hasAnyRole('USER','SYSTEM_ADMIN','CS_AGENT')")
    ApiResponse<Map<String, Object>> reopenTicket(@PathVariable String ticketNo,
                                                  @RequestParam(required = false) String remark,
                                                  @RequestParam(required = false) String idempotencyKey,
                                                  @RequestHeader(value = "X-Idempotency-Key", required = false) String idempHeader,
                                                  @AuthenticationPrincipal AuthPrincipal p,
                                                  HttpServletRequest r) {
        boolean staff = isStaff(p);
        String key = firstNonBlank(idempHeader, idempotencyKey);
        tx.executeWithoutResult(status -> {
            Map<String, Object> t = loadTicketForUpdate(ticketNo);
            if (!staff && ((Number) t.get("user_id")).longValue() != p.userId()) {
                throw new BusinessException("SC40303", "无权重开该工单");
            }
            if (hasIdempotencyRecord("TICKET", ticketNo, "REOPEN", key)) {
                return;
            }
            String current = String.valueOf(t.get("status"));
            ServiceStateMachine.requireTicketTransition(current, "OPEN");
            long ticketId = ((Number) t.get("id")).longValue();
            jdbc.update("""
                    UPDATE service_ticket
                    SET status='OPEN', assignee_id=NULL, resolved_at=NULL, closed_at=NULL,
                        reopen_count=reopen_count + 1, updated_at=CURRENT_TIMESTAMP
                    WHERE id=?
                    """, ticketId);
            logTicket(ticketId, "REOPEN", p.userId(), firstNonBlank(remark, "工单重开"));
            slaService.syncTicketStatus(ticketId, "OPEN", Instant.now());
            recordIdempotency("TICKET", ticketNo, "REOPEN", key, "OPEN");
        });
        return ok(ticketDetail(ticketNo, p.userId(), staff), r);
    }

    @GetMapping("/admin/service/tickets")
    @PreAuthorize("hasAnyRole('SYSTEM_ADMIN','CS_AGENT','OPS')")
    ApiResponse<List<Map<String, Object>>> adminTickets(@RequestParam(required = false) String status,
                                                        HttpServletRequest r) {
        String sql = """
                SELECT ticket_no,user_id,order_no,aftersale_no,category,priority,status,reopen_count,title,
                       sla_due_at,sla_breached,sla_breached_at,created_at
                FROM service_ticket
                """ + (status == null || status.isBlank() ? "" : " WHERE status=?") + " ORDER BY created_at DESC LIMIT 100";
        return ok(jdbc.query(sql, (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("ticketNo", rs.getString("ticket_no"));
            m.put("userId", rs.getObject("user_id"));
            m.put("orderNo", rs.getString("order_no"));
            m.put("aftersaleNo", rs.getString("aftersale_no"));
            m.put("category", rs.getString("category"));
            m.put("priority", rs.getString("priority"));
            m.put("status", rs.getString("status"));
            m.put("reopenCount", rs.getInt("reopen_count"));
            m.put("title", rs.getString("title"));
            m.put("slaDueAt", rs.getTimestamp("sla_due_at"));
            m.put("slaBreached", rs.getBoolean("sla_breached"));
            m.put("slaBreachedAt", rs.getTimestamp("sla_breached_at"));
            m.put("createdAt", rs.getTimestamp("created_at"));
            return m;
        }, status == null || status.isBlank() ? new Object[0] : new Object[]{status}), r);
    }

    @GetMapping("/admin/service/sla-breach-summary")
    @PreAuthorize("hasAnyRole('SYSTEM_ADMIN','OPS','CS_AGENT')")
    ApiResponse<Map<String, Object>> slaBreachSummary(HttpServletRequest r) {
        return ok(slaService.summary(Instant.now()), r);
    }

    @GetMapping("/admin/service/sla-breaches")
    @PreAuthorize("hasAnyRole('SYSTEM_ADMIN','OPS','CS_AGENT')")
    ApiResponse<List<Map<String, Object>>> slaBreaches(@RequestParam(required = false) String ticketNo,
                                                        @RequestParam(required = false) String orderNo,
                                                        @RequestParam(required = false) String aftersaleNo,
                                                        @RequestParam(required = false) String traceStatus,
                                                        HttpServletRequest r) {
        return ok(slaService.listBreaches(ticketNo, orderNo, aftersaleNo, traceStatus, Instant.now()), r);
    }

    @PostMapping("/admin/service/sla-breaches/scan")
    @PreAuthorize("hasAnyRole('SYSTEM_ADMIN','OPS','CS_AGENT')")
    ApiResponse<Map<String, Object>> scanSlaBreaches(HttpServletRequest r) {
        int persisted = slaService.scanAndPersistBreaches(Instant.now());
        Map<String, Object> result = new LinkedHashMap<>(slaService.summary(Instant.now()));
        result.put("newlyPersisted", persisted);
        return ok(result, r);
    }

    @PostMapping("/internal/service/aftersale-stages")
    ApiResponse<Map<String, Object>> syncAftersaleStage(@RequestHeader(value = "X-Internal-Key", required = false) String key,
                                                        @Valid @RequestBody AftersaleStageSync body,
                                                        HttpServletRequest r) {
        InternalServiceAccess.require(key, internalKey);
        Instant now = Instant.now();
        Timestamp nowTs = Timestamp.from(now);
        String orderNo = body.orderNo().trim();
        String aftersaleNo = trimToNull(body.aftersaleNo());
        String stage = body.aftersaleStage().trim().toUpperCase();
        String orderStatus = trimToNull(body.orderStatus());
        String source = firstNonBlank(body.source(), "INTERNAL_SYNC");

        tx.executeWithoutResult(status -> {
            List<Map<String, Object>> existing = aftersaleNo != null
                    ? jdbc.queryForList("SELECT id FROM service_aftersale_stage WHERE aftersale_no=? FOR UPDATE", aftersaleNo)
                    : jdbc.queryForList("SELECT id FROM service_aftersale_stage WHERE order_no=? AND aftersale_no IS NULL FOR UPDATE", orderNo);
            if (existing.isEmpty()) {
                jdbc.update("""
                        INSERT INTO service_aftersale_stage
                          (id, order_no, aftersale_no, user_id, merchant_id, order_status, aftersale_stage, source, detail, synced_at, updated_at)
                        VALUES(?,?,?,?,?,?,?,?,?,?,?)
                        """, DistributedId.next(), orderNo, aftersaleNo, body.userId(), body.merchantId(),
                        orderStatus, stage, source, body.detail(), nowTs, nowTs);
            } else {
                jdbc.update("""
                        UPDATE service_aftersale_stage
                        SET order_no=?, user_id=COALESCE(?, user_id), merchant_id=COALESCE(?, merchant_id),
                            order_status=COALESCE(?, order_status), aftersale_stage=?, source=?, detail=COALESCE(?, detail),
                            synced_at=?, updated_at=?
                        WHERE id=?
                        """, orderNo, body.userId(), body.merchantId(), orderStatus, stage, source, body.detail(),
                        nowTs, nowTs, existing.getFirst().get("id"));
            }
        });
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("orderNo", orderNo);
        out.put("aftersaleNo", aftersaleNo);
        out.put("orderStatus", orderStatus);
        out.put("aftersaleStage", stage);
        out.put("source", source);
        return ok(out, r);
    }

    @GetMapping("/admin/service/case-lookup")
    @PreAuthorize("hasAnyRole('SYSTEM_ADMIN','CS_AGENT','OPS')")
    ApiResponse<Map<String, Object>> caseLookup(@RequestParam(required = false) String orderNo,
                                                @RequestParam(required = false) String aftersaleNo,
                                                @RequestParam(required = false) Long userId,
                                                @AuthenticationPrincipal AuthPrincipal p,
                                                HttpServletRequest r) {
        return ok(resolveCaseContext(orderNo, aftersaleNo, userId, p, r.getAttribute("requestId")), r);
    }

    @GetMapping("/admin/service/orders/{orderNo}/context")
    @PreAuthorize("hasAnyRole('SYSTEM_ADMIN','CS_AGENT','OPS')")
    ApiResponse<Map<String, Object>> orderContext(@PathVariable String orderNo,
                                                  @RequestParam(required = false) String aftersaleNo,
                                                  @RequestParam(required = false) Long userId,
                                                  @AuthenticationPrincipal AuthPrincipal p,
                                                HttpServletRequest r) {
        return ok(resolveCaseContext(orderNo, aftersaleNo, userId, p, r.getAttribute("requestId")), r);
    }

    @PostMapping("/messages/send")
    @PreAuthorize("hasAnyRole('USER','SYSTEM_ADMIN')")
    @Transactional
    ApiResponse<Map<String, Object>> sendMessage(@Valid @RequestBody NotifyBody body,
                                                 @AuthenticationPrincipal AuthPrincipal p,
                                                 HttpServletRequest r) {
        long receiver = body.receiverId() == null ? p.userId() : body.receiverId();
        if (!p.hasRole("SYSTEM_ADMIN") && receiver != p.userId()) {
            throw new BusinessException("SC40302", "只能给自己发送测试消息");
        }
        return ok(enqueueNotify(body.scene(), body.channel(), receiver, body.payload()), r);
    }

    @PostMapping("/internal/messages/send")
    @Transactional
    ApiResponse<Map<String, Object>> internalSend(@RequestHeader(value = "X-Internal-Key", required = false) String key,
                                                  @Valid @RequestBody NotifyBody body,
                                                  HttpServletRequest r) {
        InternalServiceAccess.require(key, internalKey);
        long receiver = body.receiverId() == null ? 0L : body.receiverId();
        if (receiver <= 0) throw new BusinessException("SC40001", "receiverId 必填");
        return ok(enqueueNotify(body.scene(), body.channel(), receiver, body.payload()), r);
    }

    @GetMapping("/user/messages")
    @PreAuthorize("hasRole('USER')")
    ApiResponse<List<Map<String, Object>>> myMessages(@AuthenticationPrincipal AuthPrincipal p, HttpServletRequest r) {
        return ok(jdbc.query("""
                SELECT task_no, scene, channel, status, payload_json, created_at
                FROM notification_task WHERE receiver_id=? ORDER BY created_at DESC LIMIT 50
                """, (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("taskNo", rs.getString("task_no"));
            m.put("scene", rs.getString("scene"));
            m.put("channel", rs.getString("channel"));
            m.put("status", rs.getString("status"));
            m.put("payload", rs.getString("payload_json"));
            m.put("createdAt", rs.getTimestamp("created_at"));
            return m;
        }, p.userId()), r);
    }

    private Map<String, Object> resolveCaseContext(String rawOrderNo, String rawAftersaleNo, Long requestedUserId,
                                                   AuthPrincipal principal, Object requestId) {
        String orderNo = trimToNull(rawOrderNo);
        String aftersaleNo = trimToNull(rawAftersaleNo);
        if (orderNo == null && aftersaleNo == null) {
            throw new BusinessException("SC40002", "orderNo 或 aftersaleNo 至少填写一个");
        }
        if ((orderNo != null && orderNo.length() > 64) || (aftersaleNo != null && aftersaleNo.length() > 64)
                || (requestedUserId != null && requestedUserId <= 0)) {
            throw new BusinessException("SC40002", "无效的售后查询参数");
        }
        boolean oversight = ChatAccess.admin(principal)
                || ("BACKOFFICE".equals(principal.audience()) && principal.hasRole("OPS"));
        if (!oversight && !ChatAccess.agent(principal)) throw new BusinessException("SC40301", "无权查询售后");

        CaseRef ref = new CaseRef(orderNo, aftersaleNo);
        long resolvedUserId = requestedUserId == null ? findCaseBuyer(ref, principal, oversight) : requestedUserId;
        chatAccess.audit("CASE_LOOKUP", principal, Objects.toString(orderNo, "") + "/" +
                Objects.toString(aftersaleNo, ""), resolvedUserId, requestId);

        var aftersaleRemote = lookupClient.lookupAftersale(orderNo, aftersaleNo, resolvedUserId);
        List<Map<String, Object>> stages = queryStages(ref, resolvedUserId);
        List<Map<String, Object>> tickets = queryCaseTickets(ref, resolvedUserId);
        List<Map<String, Object>> sessions = queryCaseSessions(ref, resolvedUserId);
        List<Map<String, Object>> notifications = queryCaseNotifications(ref, resolvedUserId);
        List<Map<String, Object>> breaches = queryCaseBreaches(tickets);

        if (orderNo == null) {
            orderNo = firstNonBlank((String) aftersaleRemote.details().get("orderNo"), firstNonBlank(
                    firstNonNullValue(stages, "orderNo"), firstNonBlank(firstNonNullValue(tickets, "orderNo"),
                    firstNonNullValue(sessions, "orderNo"))));
        }
        if (aftersaleNo == null) {
            aftersaleNo = firstNonBlank(firstNonNullValue(stages, "aftersaleNo"), firstNonBlank(
                    firstNonNullValue(tickets, "aftersaleNo"), firstNonNullValue(sessions, "aftersaleNo")));
        }
        var tradeRemote = lookupClient.lookupOrder(orderNo, resolvedUserId);

        String orderStatus = "UNKNOWN";
        String orderSource = "NONE";
        if ("FOUND".equals(tradeRemote.lookupStatus()) && tradeRemote.stage() != null) {
            orderStatus = tradeRemote.stage();
            orderSource = "TRADE_SERVICE";
        } else if (!stages.isEmpty() && stages.getFirst().get("orderStatus") != null) {
            orderStatus = String.valueOf(stages.getFirst().get("orderStatus"));
            orderSource = "LOCAL_STAGE_CACHE";
        } else if (hasNotificationScene(notifications, "ORDER_PAID")) {
            orderStatus = "PAID";
            orderSource = "NOTIFICATION_TASK";
        }

        String aftersaleStage = "NONE";
        String stageSource = "NONE";
        if ("FOUND".equals(aftersaleRemote.lookupStatus()) && aftersaleRemote.stage() != null) {
            aftersaleStage = aftersaleRemote.stage();
            stageSource = "AFTERSALE_SERVICE";
        } else if (!stages.isEmpty() && stages.getFirst().get("aftersaleStage") != null) {
            aftersaleStage = String.valueOf(stages.getFirst().get("aftersaleStage"));
            stageSource = "LOCAL_STAGE_CACHE";
        } else {
            String inferred = inferAftersaleStageFromNotifications(notifications);
            if (inferred != null) {
                aftersaleStage = inferred;
                stageSource = "NOTIFICATION_TASK";
            } else if (aftersaleNo != null) {
                aftersaleStage = "UNKNOWN";
                stageSource = "UNRESOLVED";
            }
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("orderNo", orderNo);
        out.put("aftersaleNo", aftersaleNo);
        out.put("userId", resolvedUserId);
        out.put("orderStatus", orderStatus);
        out.put("orderSource", orderSource);
        out.put("tradeLookupStatus", tradeRemote.lookupStatus());
        out.put("tradeDetails", tradeRemote.details());
        out.put("aftersaleStage", aftersaleStage);
        out.put("aftersaleStageSource", stageSource);
        out.put("aftersaleLookupStatus", aftersaleRemote.lookupStatus());
        out.put("aftersaleDetails", aftersaleRemote.details());
        out.put("aftersaleStages", stages);
        out.put("tickets", tickets);
        out.put("slaBreaches", breaches);
        out.put("sessions", sessions);
        out.put("notifications", notifications);
        return out;
    }

    private long findCaseBuyer(CaseRef ref, AuthPrincipal principal, boolean oversight) {
        Set<Long> buyers = new HashSet<>();
        buyers.addAll(localBuyers("service_ticket", "assignee_id", ref, principal, oversight));
        buyers.addAll(localBuyers("service_session", "agent_id", ref, principal, oversight));
        if (oversight) buyers.addAll(localBuyers("service_aftersale_stage", null, ref, principal, true));
        if (buyers.isEmpty()) throw new BusinessException("SC40306", "缺少有权访问的买家记录，请指定 userId");
        if (buyers.size() > 1) throw new BusinessException("SC40906", "存在多个买家，请指定 userId");
        return buyers.iterator().next();
    }

    private List<Long> localBuyers(String table, String assignmentColumn, CaseRef ref,
                                  AuthPrincipal principal, boolean oversight) {
        String sql = "SELECT DISTINCT c.user_id FROM " + table + " c";
        List<Object> args = ref.arguments();
        if (!oversight) {
            sql += " JOIN service_agent a ON a.id=c." + assignmentColumn + " AND a.user_id=?";
            args.addFirst(principal.userId());
        }
        return jdbc.queryForList(sql + " WHERE c.user_id>0 AND " + ref.predicate() + " LIMIT 2", Long.class,
                args.toArray());
    }

    private record CaseRef(String orderNo, String aftersaleNo) {
        String predicate() {
            if (orderNo == null) return "c.aftersale_no=?";
            return aftersaleNo == null ? "c.order_no=?" : "c.order_no=? AND c.aftersale_no=?";
        }

        List<Object> arguments() {
            List<Object> args = new ArrayList<>();
            if (orderNo != null) args.add(orderNo);
            if (aftersaleNo != null) args.add(aftersaleNo);
            return args;
        }

        Object[] forBuyer(long buyerId) {
            var args = arguments();
            args.addFirst(buyerId);
            return args.toArray();
        }

        boolean matches(JsonNode payload) {
            return (orderNo == null || orderNo.equals(payload.path("orderNo").asText()))
                    && (aftersaleNo == null || aftersaleNo.equals(payload.path("aftersaleNo").asText()));
        }
    }

    private List<Map<String, Object>> queryStages(CaseRef ref, long buyerId) {
        String sql = """
                SELECT order_no, aftersale_no, user_id, merchant_id, order_status, aftersale_stage, source, detail, synced_at
                FROM service_aftersale_stage c WHERE c.user_id=? AND
                """ + ref.predicate() + " ORDER BY updated_at DESC, id DESC LIMIT 50";
        return jdbc.query(sql, (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("orderNo", rs.getString("order_no"));
            m.put("aftersaleNo", rs.getString("aftersale_no"));
            m.put("userId", rs.getObject("user_id"));
            m.put("merchantId", rs.getObject("merchant_id"));
            m.put("orderStatus", rs.getString("order_status"));
            m.put("aftersaleStage", rs.getString("aftersale_stage"));
            m.put("source", rs.getString("source"));
            m.put("detail", rs.getString("detail"));
            m.put("syncedAt", rs.getTimestamp("synced_at"));
            return m;
        }, ref.forBuyer(buyerId));
    }

    private List<Map<String, Object>> queryCaseTickets(CaseRef ref, long buyerId) {
        String sql = """
                SELECT ticket_no, user_id, order_no, aftersale_no, category, priority, status,
                       assignee_id, reopen_count, title, sla_due_at, sla_breached, sla_breached_at, created_at
                FROM service_ticket c WHERE c.user_id=? AND
                """ + ref.predicate() + " ORDER BY created_at DESC, id DESC LIMIT 50";
        return jdbc.query(sql, (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("ticketNo", rs.getString("ticket_no"));
            m.put("userId", rs.getObject("user_id"));
            m.put("orderNo", rs.getString("order_no"));
            m.put("aftersaleNo", rs.getString("aftersale_no"));
            m.put("category", rs.getString("category"));
            m.put("priority", rs.getString("priority"));
            m.put("status", rs.getString("status"));
            m.put("assigneeId", rs.getObject("assignee_id"));
            m.put("reopenCount", rs.getInt("reopen_count"));
            m.put("title", rs.getString("title"));
            m.put("slaDueAt", rs.getTimestamp("sla_due_at"));
            m.put("slaBreached", rs.getBoolean("sla_breached"));
            m.put("slaBreachedAt", rs.getTimestamp("sla_breached_at"));
            m.put("createdAt", rs.getTimestamp("created_at"));
            return m;
        }, ref.forBuyer(buyerId));
    }

    private List<Map<String, Object>> queryCaseBreaches(List<Map<String, Object>> tickets) {
        var refs = tickets.stream().map(ticket -> ticket.get("ticketNo")).distinct().toList();
        if (refs.isEmpty()) return List.of();
        String sql = """
                SELECT ticket_no, order_no, aftersale_no, priority, ticket_status,
                       sla_due_at, breached_at, overdue_seconds, resolved_at, trace_status
                FROM service_sla_breach WHERE ticket_no IN (
                """ + String.join(",", Collections.nCopies(refs.size(), "?")) + ") ORDER BY breached_at DESC LIMIT 50";
        return jdbc.query(sql, (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("ticketNo", rs.getString("ticket_no"));
            m.put("orderNo", rs.getString("order_no"));
            m.put("aftersaleNo", rs.getString("aftersale_no"));
            m.put("priority", rs.getString("priority"));
            m.put("ticketStatus", rs.getString("ticket_status"));
            m.put("slaDueAt", rs.getTimestamp("sla_due_at"));
            m.put("breachedAt", rs.getTimestamp("breached_at"));
            m.put("overdueSeconds", rs.getLong("overdue_seconds"));
            m.put("resolvedAt", rs.getTimestamp("resolved_at"));
            m.put("traceStatus", rs.getString("trace_status"));
            return m;
        }, refs.toArray());
    }

    private List<Map<String, Object>> queryCaseSessions(CaseRef ref, long buyerId) {
        String sql = """
                SELECT session_no, user_id, agent_id, order_no, aftersale_no, status, queue_position, reopen_count, created_at
                FROM service_session c WHERE c.user_id=? AND
                """ + ref.predicate() + " ORDER BY created_at DESC, id DESC LIMIT 50";
        return jdbc.query(sql, (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("sessionNo", rs.getString("session_no"));
            m.put("userId", rs.getObject("user_id"));
            m.put("agentId", rs.getObject("agent_id"));
            m.put("orderNo", rs.getString("order_no"));
            m.put("aftersaleNo", rs.getString("aftersale_no"));
            m.put("status", rs.getString("status"));
            m.put("queuePosition", rs.getInt("queue_position"));
            m.put("reopenCount", rs.getInt("reopen_count"));
            m.put("createdAt", rs.getTimestamp("created_at"));
            return m;
        }, ref.forBuyer(buyerId));
    }

    private List<Map<String, Object>> queryCaseNotifications(CaseRef ref, long buyerId) {
        var rows = jdbc.query("""
                SELECT task_no, scene, channel, receiver_id, status, payload_json, created_at
                FROM notification_task WHERE receiver_id=? ORDER BY created_at DESC, id DESC LIMIT 200
                """, (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("taskNo", rs.getString("task_no"));
            m.put("scene", rs.getString("scene"));
            m.put("channel", rs.getString("channel"));
            m.put("receiverId", rs.getObject("receiver_id"));
            m.put("status", rs.getString("status"));
            m.put("payload", rs.getString("payload_json"));
            m.put("createdAt", rs.getTimestamp("created_at"));
            return m;
        }, buyerId);
        return rows.stream().filter(row -> {
            JsonNode payload = parseJson(row.get("payload"));
            return payload != null && ref.matches(payload);
        }).toList();
    }

    private void claimLockedSession(Map<String, Object> session, String sessionNo, long agentId, long skillId,
                                    long operatorId, String key) {
        int reserved = jdbc.update("""
                UPDATE service_agent SET active_sessions=active_sessions+1
                WHERE id=? AND user_id=? AND skill_group_id=? AND status='ONLINE' AND active_sessions<max_sessions
                """, agentId, operatorId, skillId);
        if (reserved != 1) throw new BusinessException("SC40903", "坐席当前暂无空闲接待名额");
        jdbc.update("""
                UPDATE service_session SET agent_id=?, status='ASSIGNED', queue_position=0,
                    assigned_at=CURRENT_TIMESTAMP, updated_at=CURRENT_TIMESTAMP WHERE id=?
                """, agentId, session.get("id"));
        appendMessage(((Number) session.get("id")).longValue(), sessionNo, "SYSTEM", operatorId, "TEXT",
                "会话已分配至坐席 " + agentId);
        recordIdempotency("SESSION", sessionNo, "ASSIGN", key, "ASSIGNED");
    }

    private void transferLockedSession(Map<String, Object> session, String sessionNo, Long oldAgentId,
                                       long targetAgentId, AuthPrincipal principal) {
        long sid = ((Number) session.get("id")).longValue();
        String current = String.valueOf(session.get("status"));
        if (oldAgentId != null && oldAgentId < targetAgentId) {
            lockAgent(oldAgentId);
            lockAgent(targetAgentId);
        } else {
            lockAgent(targetAgentId);
            if (oldAgentId != null && !Objects.equals(oldAgentId, targetAgentId)) {
                lockAgent(oldAgentId);
            }
        }
        var target = jdbc.queryForList("SELECT skill_group_id FROM service_agent WHERE id=?", Long.class, targetAgentId);
        if (target.isEmpty()) throw new BusinessException("SC40404", "目标坐席不存在");
        if (!ChatAccess.admin(principal) && !target.getFirst().equals(asLong(session.get("skill_group_id")))) {
            throw new BusinessException("SC40301", "只能转接至同一技能组");
        }
        int reserved = jdbc.update("""
                UPDATE service_agent
                SET active_sessions = active_sessions + 1
                WHERE id=? AND status='ONLINE' AND active_sessions < max_sessions
                """, targetAgentId);
        if (reserved != 1) {
            throw new BusinessException("SC40903", "目标坐席不在线或接待容量已满");
        }
        if (oldAgentId != null && ("ASSIGNED".equals(current) || "ACTIVE".equals(current))) {
            releaseAgentSlot(oldAgentId);
        }
        jdbc.update("""
                UPDATE service_session
                SET agent_id=?, status='ASSIGNED', queue_position=0, assigned_at=CURRENT_TIMESTAMP, updated_at=CURRENT_TIMESTAMP
                WHERE id=?
                """, targetAgentId, sid);
        appendMessage(sid, sessionNo, "SYSTEM", principal.userId(), "TEXT", "会话已转接至坐席 " + targetAgentId);
    }

    private void lockSkillGroup(long skillId) {
        var rows = jdbc.queryForList("SELECT id FROM service_skill_group WHERE id=? FOR UPDATE", skillId);
        if (rows.isEmpty()) {
            throw new BusinessException("SC40403", "技能组不存在");
        }
    }

    private void lockAgent(long agentId) {
        jdbc.queryForList("SELECT id FROM service_agent WHERE id=? FOR UPDATE", agentId);
    }

    private Long reserveSpecificAgent(long agentId) {
        lockAgent(agentId);
        int updated = jdbc.update("""
                UPDATE service_agent
                SET active_sessions = active_sessions + 1
                WHERE id=? AND status='ONLINE' AND active_sessions < max_sessions
                """, agentId);
        return updated == 1 ? agentId : null;
    }

    private Long reserveAgent(long skillId, Long preferredAgentId) {
        if (preferredAgentId != null) {
            var prefRows = jdbc.queryForList(
                    "SELECT id FROM service_agent WHERE id=? AND skill_group_id=? AND status='ONLINE' AND active_sessions < max_sessions FOR UPDATE",
                    preferredAgentId, skillId);
            if (!prefRows.isEmpty()) {
                int updated = jdbc.update("""
                        UPDATE service_agent
                        SET active_sessions = active_sessions + 1
                        WHERE id=? AND status='ONLINE' AND active_sessions < max_sessions
                        """, preferredAgentId);
                if (updated == 1) {
                    return preferredAgentId;
                }
            }
        }
        var candidates = jdbc.queryForList("""
                SELECT id FROM service_agent
                WHERE skill_group_id=? AND status='ONLINE' AND active_sessions < max_sessions
                ORDER BY active_sessions ASC, id ASC
                FOR UPDATE
                """, skillId);
        for (Map<String, Object> row : candidates) {
            long candidateId = ((Number) row.get("id")).longValue();
            int updated = jdbc.update("""
                    UPDATE service_agent
                    SET active_sessions = active_sessions + 1
                    WHERE id=? AND status='ONLINE' AND active_sessions < max_sessions
                    """, candidateId);
            if (updated == 1) {
                return candidateId;
            }
        }
        return null;
    }

    private void releaseAgentSlot(long agentId) {
        lockAgent(agentId);
        jdbc.update("""
                UPDATE service_agent
                SET active_sessions = CASE WHEN active_sessions > 0 THEN active_sessions - 1 ELSE 0 END
                WHERE id=?
                """, agentId);
    }

    private int nextQueue(long skillId) {
        Integer n = jdbc.queryForObject(
                "SELECT COALESCE(MAX(queue_position), 0) FROM service_session WHERE skill_group_id=? AND status='QUEUED'",
                Integer.class, skillId);
        return n == null ? 1 : n + 1;
    }

    private boolean hasIdempotencyRecord(String resourceType, String resourceNo, String action, String key) {
        if (key == null) return false;
        var rows = jdbc.queryForList("""
                SELECT id FROM service_idempotency_record
                WHERE resource_type=? AND resource_no=? AND action=? AND idempotency_key=?
                FOR UPDATE
                """, resourceType, resourceNo, action, key);
        return !rows.isEmpty();
    }

    private void recordIdempotency(String resourceType, String resourceNo, String action, String key, String status) {
        if (key == null) return;
        try {
            jdbc.update("""
                    INSERT INTO service_idempotency_record
                      (id, resource_type, resource_no, action, idempotency_key, response_status, created_at)
                    VALUES(?,?,?,?,?,?,?)
                    """, DistributedId.next(), resourceType, resourceNo, action, key, status, Timestamp.from(Instant.now()));
        } catch (DuplicateKeyException ignored) {
        }
    }

    private Map<String, Object> enqueueNotify(String scene, String channel, long receiver, Map<String, Object> payload) {
        String ch = channel == null ? "IN_APP" : channel;
        long id = DistributedId.next();
        String no = "NT" + id;
        Instant now = Instant.now();
        jdbc.update("""
                INSERT INTO notification_task(id,task_no,scene,channel,receiver_id,payload_json,status,created_at,updated_at)
                VALUES(?,?,?,?,?,?,'PENDING',?,?)
                """, id, no, scene, ch, receiver, json(payload == null ? Map.of() : payload),
                Timestamp.from(now), Timestamp.from(now));
        jdbc.update("UPDATE notification_task SET status='SENT', updated_at=CURRENT_TIMESTAMP WHERE id=?", id);
        jdbc.update("""
                INSERT INTO notification_record(id,task_id,provider_message_id,result,detail,sent_at)
                VALUES(?,?,?,?,?,?)
                """, DistributedId.next(), id, "SIM-" + id, "SUCCESS", "模拟渠道发送成功", Timestamp.from(Instant.now()));
        return Map.of("taskNo", no, "status", "SENT", "channel", ch);
    }

    private String appendMessage(long sessionId, String sessionNo, String senderType, long senderId,
                                 String contentType, String content) {
        long id = DistributedId.next();
        Instant sentAt = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        jdbc.update("""
                INSERT INTO service_message(id,session_id,sender_type,sender_id,content_type,content,sent_at)
                VALUES(?,?,?,?,?,?,?)
                """, id, sessionId, senderType, senderId, contentType, content, Timestamp.from(sentAt));
        String messageId = Long.toString(id);
        if (chatFanout != null) {
            chatFanout.afterCommit(new ChatEvent(sessionNo,
                    new ChatEvent.Message(messageId, senderType, senderId, contentType, content, sentAt)));
        }
        return messageId;
    }

    private Map<String, Object> sessionDetail(Map<String, Object> s) {
        String status = String.valueOf(s.get("status"));
        int queuePos = s.get("queue_position") instanceof Number n ? n.intValue() : 0;
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("sessionNo", s.get("session_no"));
        d.put("status", status);
        d.put("queuePosition", queuePos);
        if ("QUEUED".equals(status)) {
            Integer ahead = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM service_session WHERE skill_group_id=? AND status='QUEUED' AND queue_position < ?",
                    Integer.class, s.get("skill_group_id"), queuePos);
            int aheadCount = ahead == null ? 0 : ahead;
            d.put("aheadCount", aheadCount);
            d.put("queueFeedback", "当前坐席忙，已进入排队队列，前方还有 " + aheadCount + " 位");
        }
        d.put("agentId", s.get("agent_id"));
        d.put("skillGroupId", s.get("skill_group_id"));
        d.put("orderNo", s.get("order_no"));
        d.put("aftersaleNo", s.get("aftersale_no"));
        d.put("reopenCount", s.get("reopen_count"));
        d.put("createdAt", s.get("created_at"));
        d.put("closedAt", s.get("closed_at"));
        return d;
    }

    private Map<String, Object> loadTicket(String no) {
        var rows = jdbc.queryForList("SELECT * FROM service_ticket WHERE ticket_no=?", no);
        if (rows.isEmpty()) throw new BusinessException("SC40402", "工单不存在");
        return rows.getFirst();
    }

    private Map<String, Object> loadTicketForUpdate(String no) {
        var rows = jdbc.queryForList("SELECT * FROM service_ticket WHERE ticket_no=? FOR UPDATE", no);
        if (rows.isEmpty()) throw new BusinessException("SC40402", "工单不存在");
        return rows.getFirst();
    }

    private Map<String, Object> ticketDetail(String no, long userId, boolean staff) {
        Map<String, Object> t = loadTicket(no);
        if (!staff) {
            long owner = ((Number) t.get("user_id")).longValue();
            Long merchantId = asLong(t.get("merchant_id"));
            boolean merchantOk = false;
            try {
                long mid = TenantContext.requireMerchantId();
                merchantOk = merchantId != null && merchantId == mid;
            } catch (Exception ignored) {
            }
            if (owner != userId && !merchantOk) {
                throw new BusinessException("SC40303", "无权查看该工单");
            }
        }
        String status = String.valueOf(t.get("status"));
        boolean duePassed = TicketSla.breached(
                t.get("sla_due_at") == null ? null : ((Timestamp) t.get("sla_due_at")).toInstant(), Instant.now());
        boolean openBreached = duePassed && !"RESOLVED".equals(status) && !"CLOSED".equals(status);
        if (openBreached) {
            slaService.scanAndPersistBreaches(Instant.now());
            t = loadTicket(no);
        }

        Map<String, Object> d = new LinkedHashMap<>();
        d.put("ticketNo", t.get("ticket_no"));
        d.put("status", status);
        d.put("orderNo", t.get("order_no"));
        d.put("aftersaleNo", t.get("aftersale_no"));
        d.put("category", t.get("category"));
        d.put("priority", t.get("priority"));
        d.put("reopenCount", t.get("reopen_count"));
        d.put("title", t.get("title"));
        d.put("content", t.get("content"));
        d.put("slaDueAt", t.get("sla_due_at"));
        d.put("assigneeId", t.get("assignee_id"));
        d.put("createdAt", t.get("created_at"));
        d.put("resolvedAt", t.get("resolved_at"));
        d.put("closedAt", t.get("closed_at"));
        d.put("slaBreached", openBreached);
        d.put("slaBreachedAt", t.get("sla_breached_at"));
        d.put("logs", jdbc.query(
                "SELECT action,operator_id,content,created_at FROM service_ticket_log WHERE ticket_id=? ORDER BY created_at, id",
                (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("action", rs.getString("action"));
                    m.put("operatorId", rs.getLong("operator_id"));
                    m.put("content", rs.getString("content"));
                    m.put("createdAt", rs.getTimestamp("created_at"));
                    return m;
                }, t.get("id")));
        d.put("slaBreaches", jdbc.query(
                """
                SELECT trace_status, breached_at, overdue_seconds, resolved_at, detail
                FROM service_sla_breach WHERE ticket_id=? ORDER BY breached_at DESC, id DESC
                """,
                (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("traceStatus", rs.getString("trace_status"));
                    m.put("breachedAt", rs.getTimestamp("breached_at"));
                    m.put("overdueSeconds", rs.getLong("overdue_seconds"));
                    m.put("resolvedAt", rs.getTimestamp("resolved_at"));
                    m.put("detail", rs.getString("detail"));
                    return m;
                }, t.get("id")));
        return d;
    }

    private void logTicket(long ticketId, String action, long operatorId, String content) {
        jdbc.update("INSERT INTO service_ticket_log(id,ticket_id,action,operator_id,content,created_at) VALUES(?,?,?,?,?,?)",
                DistributedId.next(), ticketId, action, operatorId, content, Timestamp.from(Instant.now()));
    }

    private static boolean isStaff(AuthPrincipal p) {
        return p.hasRole("SYSTEM_ADMIN") || p.hasRole("CS_AGENT");
    }

    private static Long asLong(Object v) {
        return v instanceof Number n ? n.longValue() : null;
    }

    private static String trimToNull(String v) {
        if (v == null) return null;
        String t = v.trim();
        return t.isEmpty() ? null : t;
    }

    private static String firstNonBlank(String a, String b) {
        String ta = trimToNull(a);
        return ta != null ? ta : trimToNull(b);
    }

    private static String firstNonNullValue(List<Map<String, Object>> rows, String key) {
        for (Map<String, Object> row : rows) {
            if (row.get(key) != null) {
                String v = trimToNull(String.valueOf(row.get(key)));
                if (v != null) return v;
            }
        }
        return null;
    }

    private static boolean hasNotificationScene(List<Map<String, Object>> notifications, String scene) {
        for (Map<String, Object> n : notifications) {
            if (scene.equals(String.valueOf(n.get("scene")))) return true;
        }
        return false;
    }

    private static String inferAftersaleStageFromNotifications(List<Map<String, Object>> notifications) {
        for (Map<String, Object> n : notifications) {
            String stage = NOTIFICATION_AFTERSALE_STAGES.get(String.valueOf(n.get("scene")));
            if (stage != null) return stage;
        }
        return null;
    }

    private JsonNode parseJson(Object raw) {
        if (raw == null) return null;
        try {
            return mapper.readTree(String.valueOf(raw));
        } catch (Exception e) {
            return null;
        }
    }

    private String json(Object v) {
        try {
            return mapper.writeValueAsString(v);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static <T> ApiResponse<T> ok(T d, HttpServletRequest r) {
        return ApiResponse.success(d, String.valueOf(r.getAttribute("requestId")));
    }

    record OpenSession(Long skillGroupId, String source, String orderNo, String aftersaleNo, String idempotencyKey) {}
    record ChatBody(@NotBlank @Size(max = 2000) String content) {}
    record TicketBody(@NotBlank String category,
                      @Pattern(regexp = "LOW|NORMAL|HIGH|URGENT") String priority,
                      @NotBlank String title,
                      @NotBlank String content,
                      Long merchantId,
                      String orderNo,
                      String aftersaleNo,
                      String idempotencyKey) {}
    record NotifyBody(@NotBlank String scene, String channel, Long receiverId, Map<String, Object> payload) {}
    record AftersaleStageSync(@NotBlank String orderNo,
                              String aftersaleNo,
                              Long userId,
                              Long merchantId,
                              String orderStatus,
                              @NotBlank String aftersaleStage,
                              String source,
                              String detail) {}
}
