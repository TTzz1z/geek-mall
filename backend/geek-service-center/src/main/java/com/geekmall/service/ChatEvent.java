package com.geekmall.service;

import java.time.Instant;

record ChatEvent(String type, String sessionNo, Message message) {
    ChatEvent(String sessionNo, Message message) {
        this("MESSAGE", sessionNo, message);
    }

    record Message(String messageId, String senderType, long senderId, String contentType, String content, Instant sentAt) {}
}
