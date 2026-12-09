package com.geekmall.service;

import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import org.springframework.web.socket.server.HandshakeInterceptor;

import java.util.List;
import java.util.Map;

@Configuration
@EnableWebSocket
public class ServiceWebSocketConfig implements WebSocketConfigurer {
    private final ChatWebSocketHandler handler;
    private final ChatTickets tickets;

    public ServiceWebSocketConfig(ChatWebSocketHandler handler, ChatTickets tickets) {
        this.handler = handler;
        this.tickets = tickets;
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(handler, ChatTickets.PATH).setAllowedOrigins(tickets.origins().toArray(String[]::new))
                .addInterceptors(ticketHandshake());
    }

    static HandshakeInterceptor ticketHandshake() {
        return new HandshakeInterceptor() {
            @Override
            public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                           WebSocketHandler handler, Map<String, Object> attributes) {
                if (request instanceof ServletServerHttpRequest servlet
                        && servlet.getServletRequest().getAttribute(ChatUpgradeFilter.TICKET_ATTRIBUTE)
                        instanceof ChatTickets.Ticket ticket) {
                    attributes.put(ChatUpgradeFilter.TICKET_ATTRIBUTE, ticket);
                    return true;
                }
                response.setStatusCode(HttpStatus.UNAUTHORIZED);
                return false;
            }

            @Override
            public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                       WebSocketHandler handler, Exception exception) {
            }
        };
    }

    @Bean
    FilterRegistrationBean<ChatUpgradeFilter> chatUpgradeFilter() {
        var bean = new FilterRegistrationBean<>(new ChatUpgradeFilter(tickets));
        bean.addUrlPatterns(ChatTickets.PATH, ChatTicketController.PATH);
        bean.setOrder(Ordered.HIGHEST_PRECEDENCE);
        return bean;
    }

    @Bean
    @Order(1)
    SecurityFilterChain chatTicketSecurity(HttpSecurity http) throws Exception {
        var ticketCors = new CorsConfiguration();
        ticketCors.setAllowedOrigins(List.copyOf(tickets.origins()));
        ticketCors.setAllowedMethods(List.of("POST"));
        ticketCors.setAllowedHeaders(List.of("Authorization", "Content-Type", "X-CSRF-Token"));
        ticketCors.setAllowCredentials(true);
        return http.securityMatcher(ChatTicketController.PATH)
                .csrf(csrf -> csrf.disable())
                .cors(cors -> cors.configurationSource(request -> ticketCors))
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth.requestMatchers(HttpMethod.POST, ChatTicketController.PATH).permitAll()
                        .anyRequest().denyAll())
                .build();
    }

    @Bean
    RedisMessageListenerContainer chatSubscriptions(RedisConnectionFactory factory) {
        var container = new RedisMessageListenerContainer() {
            @Override
            public boolean isAutoStartup() {
                return false;
            }
        };
        container.setMaxSubscriptionRegistrationWaitingTime(2000);
        container.setConnectionFactory(factory);
        container.addMessageListener(handler, new ChannelTopic(ChatFanout.CHANNEL));
        return container;
    }
}
