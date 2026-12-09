package com.geekmall.gateway;

import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "server.address=127.0.0.1", "spring.cloud.nacos.discovery.enabled=false"
})
class ServiceChatWebSocketIntegrationTest {
    private static final String ORIGIN = "http://127.0.0.1:8088";
    private static DisposableServer serviceCenter;

    @LocalServerPort
    int port;

    @DynamicPropertySource
    static void upstream(DynamicPropertyRegistry properties) {
        serviceCenter = HttpServer.create().host("127.0.0.1").port(0).handle((request, response) -> {
            if (!ORIGIN.equals(request.requestHeaders().get("Origin"))) {
                return response.status(403).send();
            }
            if (!"/ws/service/chat?ticket=single-use".equals(request.uri())) {
                return response.status(401).send();
            }
            return response.sendWebsocket((incoming, outgoing) -> outgoing
                    .sendObject(Mono.delay(Duration.ofMillis(100)).map(ignored -> new TextWebSocketFrame("committed message")))
                    .then(incoming.receive().then()));
        }).bindNow();
        properties.add("geek.service-chat.ws-uri", () -> "ws://127.0.0.1:" + serviceCenter.port());
    }

    @AfterAll
    static void stopUpstream() {
        if (serviceCenter != null) {
            serviceCenter.disposeNow();
        }
    }

    @Test
    void routesAnAcceptedHandshakeAndReturnsUpstreamRejectionsAsHttp() throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            var message = new CompletableFuture<String>();
            var listener = new WebSocket.Listener() {
                @Override
                public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                    message.complete(data.toString());
                    return CompletableFuture.completedFuture(null);
                }
            };
            var socket = client.newWebSocketBuilder().header("Origin", ORIGIN).connectTimeout(Duration.ofSeconds(10))
                    .buildAsync(chatUri("single-use"), listener).get(10, TimeUnit.SECONDS);
            assertThat(message.get(10, TimeUnit.SECONDS)).isEqualTo("committed message");
            socket.abort();

            assertThatThrownBy(() -> client.newWebSocketBuilder().header("Origin", ORIGIN)
                    .connectTimeout(Duration.ofSeconds(10)).buildAsync(chatUri("expired"), new WebSocket.Listener() {})
                    .orTimeout(10, TimeUnit.SECONDS).join())
                    .isInstanceOf(CompletionException.class)
                    .cause().isInstanceOfSatisfying(WebSocketHandshakeException.class,
                            failure -> assertThat(failure.getResponse().statusCode()).isEqualTo(401));
        }
    }

    private URI chatUri(String ticket) {
        return URI.create("ws://127.0.0.1:" + port + "/ws/service/chat?ticket=" + ticket);
    }
}
