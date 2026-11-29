package com.my.tutipal_back.ai.client;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpServer;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** PT-88: only grading requests carry purpose "grade" on /v1/chat; other calls keep the old body. */
class AiClientGradePurposeTest {

    private static final List<AiClient.Message> HI = List.of(new AiClient.Message("user", "hi"));

    private final JsonMapper json = JsonMapper.builder().build();
    private final AtomicReference<String> body = new AtomicReference<>();
    private HttpServer server;
    private AiClient ai;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat", exchange -> {
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write("{\"delta\":\"{}\"}\n".getBytes(StandardCharsets.UTF_8));
            }
        });
        server.start();
        ai = new AiClient("http://127.0.0.1:" + server.getAddress().getPort(), "test-key",
                AiAccessHeaders.none(), json);
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void completeGradeSendsGradePurposeInJsonMode() {
        assertThat(ai.completeGrade("rules", HI)).isEqualTo("{}");

        JsonNode sent = json.readTree(body.get());
        assertThat(sent.path("purpose").asString()).isEqualTo("grade");
        assertThat(sent.path("json_mode").booleanValue()).isTrue();
        assertThat(sent.path("system").asString()).isEqualTo("rules");
        assertThat(sent.has("model")).isFalse();
    }

    @Test
    void completeAndChatStreamDoNotSendPurpose() {
        ai.complete("rules", HI, true);
        assertThat(json.readTree(body.get()).has("purpose")).isFalse();

        ai.chatStream("rules", HI, d -> { });
        assertThat(json.readTree(body.get()).has("purpose")).isFalse();
    }
}
