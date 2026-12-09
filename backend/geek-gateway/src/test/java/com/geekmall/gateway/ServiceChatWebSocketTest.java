package com.geekmall.gateway;

import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.PatternLayout;
import ch.qos.logback.classic.spi.LoggingEvent;
import io.netty.handler.codec.http.DefaultHttpResponse;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.websocketx.WebSocketClientHandshakeException;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.cloud.gateway.route.builder.RouteLocatorBuilder;
import org.springframework.context.support.StaticApplicationContext;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.http.server.reactive.MockServerHttpResponse;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.reactive.socket.client.WebSocketClient;
import org.springframework.web.reactive.socket.server.WebSocketService;
import org.springframework.web.server.adapter.WebHttpHandlerBuilder;
import reactor.core.publisher.Mono;

import java.net.URI;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.cloud.gateway.support.ServerWebExchangeUtils.GATEWAY_REQUEST_URL_ATTR;

class ServiceChatWebSocketTest {
    @Test
    void dedicatedRouteMatchesOnlyTheExactGetUpgrade() {
        try (var context = new StaticApplicationContext()) {
            var route = new ServiceChatWebSocket().serviceChatRoute(new RouteLocatorBuilder(context),
                    mock(WebSocketService.class), "ws://service-center:9009").getRoutes().single().block();
            assertThat(route.getId()).isEqualTo("service-center-websocket");
            assertThat(route.getUri()).isEqualTo(URI.create("ws://service-center:9009"));
            assertThat(Mono.from(route.getPredicate().apply(
                    MockServerWebExchange.from(upgrade("/ws/service/chat?ticket=unused").build()))).block()).isTrue();
            for (var request : new MockServerHttpRequest[]{
                    upgrade("/ws/service/chat/").build(), upgrade("/ws/service/%63hat").build(),
                    upgrade("/ws/service/chat;extra=1").build(), upgrade("/ws/service/chat/other").build(),
                    MockServerHttpRequest.get("/ws/service/chat").build(), MockServerHttpRequest.post("/ws/service/chat").build()
            }) {
                assertThat(Mono.from(route.getPredicate().apply(MockServerWebExchange.from(request))).block())
                        .as("route for %s %s", request.getMethod(), request.getURI()).isFalse();
            }
            assertThat(configuration().getProperty("spring.cloud.gateway.routes[4].predicates[0]"))
                    .doesNotContain("/ws/");
        }
    }

    @Test
    void upgradeQueryReachesOnlyUpstreamAndRejectedTicketNeverUpgradesTheBrowser() {
        var client = mock(WebSocketClient.class);
        var upgrades = mock(WebSocketService.class);
        var upstream = URI.create("ws://service-center:9009/ws/service/chat");
        String query = "ticket=secret%2Dvalue&ticket=duplicate";
        when(client.execute(any(), any(), any())).thenAnswer(call -> {
            assertThat(call.<URI>getArgument(0).getRawQuery()).isEqualTo(query);
            assertThat(call.<HttpHeaders>getArgument(1).getOrigin()).isEqualTo("http://127.0.0.1:8088");
            return Mono.error(new WebSocketClientHandshakeException("upstream rejected " + query,
                    new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.FORBIDDEN)));
        });
        var builder = WebHttpHandlerBuilder.webHandler(exchange -> {
            assertThat(exchange.getRequest().getURI().getRawQuery()).isNull();
            assertThat(exchange.getRequest().getQueryParams()).isEmpty();
            exchange.getAttributes().put(GATEWAY_REQUEST_URL_ATTR, upstream);
            return ServiceChatWebSocket.connect(exchange, client, upgrades);
        });
        new ServiceChatWebSocket().chatRequestRedaction().customize(builder);
        var response = new MockServerHttpResponse();
        builder.build().handle(upgrade("/ws/service/chat?" + query)
                .header(HttpHeaders.ORIGIN, "http://127.0.0.1:8088").build(), response).block();

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        verifyNoInteractions(upgrades);
    }

    @Test
    void configuredConsolePatternRedactsUpgradeQueryInMessagesAndExceptions() {
        var context = (LoggerContext) LoggerFactory.getILoggerFactory();
        var layout = new PatternLayout();
        layout.setContext(context);
        layout.setPattern(configuration().getProperty("logging.pattern.console"));
        layout.start();
        String url = "ws://service-center:9009/ws/service/chat?ticket=opaque&other=secret";
        var event = new LoggingEvent(getClass().getName(), context.getLogger(getClass()),
                ch.qos.logback.classic.Level.ERROR, "upstream failed " + url,
                new IllegalStateException("upgrade failed " + url), null);
        assertThat(layout.doLayout(event)).contains("/ws/service/chat").doesNotContain("ticket=", "opaque", "other=secret");
    }

    static MockServerHttpRequest.BaseBuilder<?> upgrade(String path) {
        return MockServerHttpRequest.method(HttpMethod.GET, URI.create(path))
                .header(HttpHeaders.UPGRADE, "websocket")
                .header(HttpHeaders.CONNECTION, "keep-alive, Upgrade")
                .header("Sec-WebSocket-Version", "13")
                .header("Sec-WebSocket-Key", "dGhlIHNhbXBsZSBub25jZQ==");
    }

    private static java.util.Properties configuration() {
        var yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new ClassPathResource("application.yml"));
        return yaml.getObject();
    }
}
