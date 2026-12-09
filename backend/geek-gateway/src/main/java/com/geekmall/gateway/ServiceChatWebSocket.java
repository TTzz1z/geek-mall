package com.geekmall.gateway;

import io.netty.channel.ChannelOption;
import io.netty.handler.codec.http.websocketx.WebSocketClientHandshakeException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.web.reactive.WebHttpHandlerBuilderCustomizer;
import org.springframework.boot.web.embedded.netty.NettyReactiveWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.cloud.gateway.route.builder.RouteLocatorBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.web.reactive.socket.CloseStatus;
import org.springframework.web.reactive.socket.WebSocketMessage;
import org.springframework.web.reactive.socket.WebSocketSession;
import org.springframework.web.reactive.socket.client.ReactorNettyWebSocketClient;
import org.springframework.web.reactive.socket.client.WebSocketClient;
import org.springframework.web.reactive.socket.server.WebSocketService;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.netty.http.client.HttpClient;
import reactor.netty.http.server.logging.AccessLogFactory;

import java.net.URI;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;

import static org.springframework.cloud.gateway.support.ServerWebExchangeUtils.GATEWAY_REQUEST_URL_ATTR;

@Configuration(proxyBeanMethods = false)
class ServiceChatWebSocket {
    static final String PATH = "/ws/service/chat";
    private static final Logger LOG = LoggerFactory.getLogger(ServiceChatWebSocket.class);
    private static final Object RAW_QUERY = new Object();
    private static final String WS_KEY = "Sec-WebSocket-Key";
    private static final String WS_VERSION = "Sec-WebSocket-Version";

    @Bean
    RouteLocator serviceChatRoute(RouteLocatorBuilder builder, WebSocketService upgrades,
                                  @Value("${geek.service-chat.ws-uri}") String upstream) {
        // The stock routing filter upgrades the browser before contacting the upstream.
        // Wait for service-center's ticket decision so a rejection remains an HTTP response.
        WebSocketClient client = new ReactorNettyWebSocketClient(HttpClient.create()
                .wiretap(false)
                .disableRetry(true)
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 3000));
        return builder.routes().route("service-center-websocket", route -> route
                .predicate(exchange -> isUpgrade(exchange.getRequest()))
                .filters(filters -> filters.filter((exchange, chain) -> connect(exchange, client, upgrades),
                        Ordered.LOWEST_PRECEDENCE - 2))
                .uri(upstream)).build();
    }

    @Bean
    WebHttpHandlerBuilderCustomizer chatRequestRedaction() {
        return builder -> builder.httpHandlerDecorator(delegate -> (request, response) -> {
            URI uri = request.getURI();
            String query = uri.getRawQuery();
            if (!PATH.equals(uri.getRawPath()) || query == null) {
                return delegate.handle(request, response);
            }
            String rawUri = uri.toString();
            URI sanitized = URI.create(rawUri.substring(0, rawUri.indexOf('?')));
            // Strip before WebFlux creates its exchange, error checkpoints and HTTP observation.
            return delegate.handle(request.mutate().uri(sanitized).build(), response)
                    .contextWrite(context -> isUpgrade(request) ? context.put(RAW_QUERY, new UpgradeQuery(query)) : context);
        });
    }

    @Bean
    WebServerFactoryCustomizer<NettyReactiveWebServerFactory> chatAccessLogRedaction() {
        return factory -> factory.addServerCustomizers(server -> server.wiretap(false).accessLog(
                Boolean.getBoolean("reactor.netty.http.server.accessLogEnabled"),
                AccessLogFactory.createFilter(args -> {
                    String target = args.uri().toString();
                    int queryStart = target.indexOf('?');
                    String path = queryStart < 0 ? target : target.substring(0, queryStart);
                    return !PATH.equals(path) && !(path.contains("://") && path.endsWith(PATH));
                })));
    }

    static boolean isUpgrade(ServerHttpRequest request) {
        HttpHeaders headers = request.getHeaders();
        if (!PATH.equals(request.getURI().getRawPath()) || !HttpMethod.GET.equals(request.getMethod())
                || !"websocket".equalsIgnoreCase(headers.getUpgrade()) || !"13".equals(headers.getFirst(WS_VERSION))
                || headers.getOrEmpty(HttpHeaders.CONNECTION).stream()
                        .flatMap(value -> Arrays.stream(value.split(",")))
                        .map(String::trim).noneMatch("upgrade"::equalsIgnoreCase)) {
            return false;
        }
        String key = headers.getFirst(WS_KEY);
        try {
            return key != null && key.length() == 24 && Base64.getDecoder().decode(key).length == 16;
        } catch (IllegalArgumentException invalidKey) {
            return false;
        }
    }

    static Mono<Void> connect(ServerWebExchange exchange, WebSocketClient client, WebSocketService upgrades) {
        return Mono.deferContextual(context -> {
            URI upstream = exchange.getRequiredAttribute(GATEWAY_REQUEST_URL_ATTR);
            UpgradeQuery query = context.getOrDefault(RAW_QUERY, null);
            URI handshakeUri = query == null ? upstream : URI.create(upstream.toASCIIString() + "?" + query.value());
            HttpHeaders headers = new HttpHeaders();
            HttpHeaders incoming = exchange.getRequest().getHeaders();
            headers.put(HttpHeaders.ORIGIN, incoming.getOrEmpty(HttpHeaders.ORIGIN));
            headers.put("X-Request-Id", incoming.getOrEmpty("X-Request-Id"));
            Sinks.Empty<Void> connected = Sinks.empty();
            Mono<Void> handshakeDeadline = connected.asMono().timeout(Duration.ofSeconds(5)).then(Mono.never());
            return Mono.firstWithSignal(client.execute(handshakeUri, headers, server -> {
                connected.tryEmitEmpty();
                Sinks.Empty<Void> relayFinished = Sinks.empty();
                // Reactor Netty's upgrade publisher ends after the handshake. The client session
                // must stay alive until the browser-side relay also finishes.
                return upgrades.handleRequest(exchange, browser -> Mono.when(
                                relay(server, browser), relay(browser, server))
                        .doFinally(signal -> relayFinished.tryEmitEmpty()))
                        .then(relayFinished.asMono());
            }), handshakeDeadline);
        }).onErrorResume(error -> {
            HttpStatus status = HttpStatus.BAD_GATEWAY;
            if (error instanceof WebSocketClientHandshakeException handshake && handshake.response() != null) {
                int code = handshake.response().status().code();
                if (List.of(400, 401, 403, 503).contains(code)) {
                    status = HttpStatus.valueOf(code);
                }
            }
            LOG.debug("service_chat_proxy_ended status={} error_type={}", status.value(), error.getClass().getSimpleName());
            exchange.getResponse().setStatusCode(status);
            return exchange.getResponse().setComplete();
        });
    }

    private static Mono<Void> relay(WebSocketSession source, WebSocketSession target) {
        return source.receive().map(WebSocketMessage::retain)
                .concatMap(message -> target.send(Mono.just(message)), 1)
                .doOnDiscard(WebSocketMessage.class, WebSocketMessage::release)
                .then(source.closeStatus().defaultIfEmpty(CloseStatus.NORMAL)
                        .filter(status -> target.isOpen())
                        .flatMap(status -> target.close(status.getCode() == 1005 ? CloseStatus.NORMAL : status)));
    }

    private record UpgradeQuery(String value) {
        @Override
        public String toString() {
            return "[redacted]";
        }
    }
}
