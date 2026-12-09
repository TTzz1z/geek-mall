package com.geekmall.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Component
class ChatFanout {
    static final String CHANNEL = "service:chat:messages:v1";
    private static final Logger log = LoggerFactory.getLogger(ChatFanout.class);

    private final StringRedisTemplate redis;
    private final ObjectMapper mapper;
    private final RedisMessageListenerContainer subscriptions;

    ChatFanout(StringRedisTemplate redis, ObjectMapper mapper, RedisMessageListenerContainer subscriptions) {
        this.redis = redis;
        this.mapper = mapper;
        this.subscriptions = subscriptions;
    }

    @Scheduled(fixedDelay = 5000)
    void startSubscription() {
        if (subscriptions.isRunning()) return;
        try {
            subscriptions.start();
        } catch (RuntimeException e) {
            subscriptions.stop();
            log.warn("Unable to subscribe to chat messages");
        }
    }

    void afterCommit(ChatEvent event) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                try {
                    redis.convertAndSend(CHANNEL, mapper.writeValueAsString(event));
                } catch (JsonProcessingException | DataAccessException e) {
                    log.warn("Unable to fan out committed chat message");
                }
            }
        });
    }
}
