package com.geekmall.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.*;
import org.springframework.web.socket.handler.AbstractWebSocketHandler;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

@Component
public class ChatWebSocketHandler extends AbstractWebSocketHandler implements MessageListener {
    private static final int MAX_MESSAGES = 64;
    private static final int MAX_BYTES = 256 * 1024;
    private static final int RECENT_IDS = 2048;
    private final ObjectMapper mapper;
    private final ChatTickets tickets;
    private final Map<String, Socket> sockets = new ConcurrentHashMap<>();
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();

    ChatWebSocketHandler(ObjectMapper mapper, ChatTickets tickets) {
        this.mapper = mapper;
        this.tickets = tickets;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        if (!(session.getAttributes().get(ChatUpgradeFilter.TICKET_ATTRIBUTE) instanceof ChatTickets.Ticket ticket)) {
            close(session, CloseStatus.POLICY_VIOLATION);
            return;
        }
        session.setTextMessageSizeLimit(1024);
        session.setBinaryMessageSizeLimit(1024);
        sockets.put(session.getId(), new Socket(session, ticket));
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        close(session, CloseStatus.POLICY_VIOLATION);
    }

    @Override
    protected void handleBinaryMessage(WebSocketSession session, BinaryMessage message) {
        close(session, CloseStatus.POLICY_VIOLATION);
    }

    @Override
    public void handleTransportError(WebSocketSession session, Throwable exception) {
        close(session, CloseStatus.SERVER_ERROR);
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        Socket socket = sockets.remove(session.getId());
        if (socket != null) socket.stop();
    }

    @Override
    public void onMessage(org.springframework.data.redis.connection.Message message, byte[] pattern) {
        byte[] body = message.getBody();
        try {
            ChatEvent event = mapper.readValue(body, ChatEvent.class);
            if (!"MESSAGE".equals(event.type()) || event.message() == null || event.message().messageId() == null) return;
            TextMessage text = new TextMessage(body);
            sockets.values().forEach(socket -> {
                if (socket.ticket.sessionNo().equals(event.sessionNo())) socket.enqueue(event.message().messageId(), text);
            });
        } catch (IOException e) {
            // Malformed events are discarded without exposing the contents.
        }
    }

    @Scheduled(fixedRate = 5000)
    void revalidateSockets() {
        sockets.values().forEach(Socket::revalidate);
    }

    @PreDestroy
    void shutdown() {
        sockets.values().forEach(socket -> close(socket.session, CloseStatus.GOING_AWAY));
        workers.shutdownNow();
    }

    private void close(WebSocketSession session, CloseStatus status) {
        Socket socket = sockets.remove(session.getId());
        if (socket != null) socket.stop();
        try {
            if (session.isOpen()) session.close(status);
        } catch (IOException ignored) {
            // The underlying connection has already failed.
        }
    }

    private final class Socket {
        private final WebSocketSession session;
        private final ChatTickets.Ticket ticket;
        private final ArrayDeque<TextMessage> queue = new ArrayDeque<>();
        private final LinkedHashSet<String> seen = new LinkedHashSet<>();
        private final AtomicBoolean revalidating = new AtomicBoolean();
        private int queuedBytes;
        private int queuedMessages;
        private boolean draining;
        private boolean stopped;

        Socket(WebSocketSession session, ChatTickets.Ticket ticket) {
            this.session = session;
            this.ticket = ticket;
        }

        void enqueue(String id, TextMessage message) {
            synchronized (this) {
                if (stopped || seen.contains(id)) return;
                if (queuedMessages >= MAX_MESSAGES || queuedBytes + message.getPayloadLength() > MAX_BYTES) {
                    stop();
                } else {
                    seen.add(id);
                    if (seen.size() > RECENT_IDS) seen.removeFirst();
                    queue.addLast(message);
                    queuedBytes += message.getPayloadLength();
                    queuedMessages++;
                    if (!draining) {
                        draining = true;
                        workers.execute(this::drain);
                    }
                    return;
                }
            }
            workers.execute(() -> close(session, CloseStatus.SESSION_NOT_RELIABLE));
        }

        void drain() {
            while (true) {
                TextMessage next;
                synchronized (this) {
                    if (stopped || queue.isEmpty()) {
                        draining = false;
                        return;
                    }
                    next = queue.removeFirst();
                }
                if (!authorized()) return;
                try {
                    synchronized (this) {
                        if (stopped) return;
                    }
                    session.sendMessage(next);
                } catch (IOException | IllegalStateException e) {
                    close(session, CloseStatus.SERVER_ERROR);
                    return;
                }
                synchronized (this) {
                    if (!stopped) {
                        queuedBytes -= next.getPayloadLength();
                        queuedMessages--;
                    }
                }
            }
        }

        void revalidate() {
            if (!revalidating.compareAndSet(false, true)) return;
            workers.execute(() -> {
                try {
                    authorized();
                } finally {
                    revalidating.set(false);
                }
            });
        }

        boolean authorized() {
            synchronized (this) {
                if (stopped) return false;
            }
            try {
                tickets.check(ticket);
                return true;
            } catch (ChatTickets.Failure e) {
                close(session, e.status == 503 ? CloseStatus.SERVICE_RESTARTED : CloseStatus.POLICY_VIOLATION);
            } catch (RuntimeException e) {
                close(session, CloseStatus.SERVER_ERROR);
            }
            return false;
        }

        synchronized void stop() {
            stopped = true;
            queue.clear();
            queuedBytes = 0;
            queuedMessages = 0;
        }
    }
}
