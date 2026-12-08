package com.my.tutipal_back.ai.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.sun.net.httpserver.HttpServer;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** AiClient.ocr calls POST /v1/ocr (contract 3.2) with the internal key; every failure is AiUnavailableException. */
class AiClientOcrTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n', 0, 0};

    private HttpServer server;
    private final AtomicReference<String> sentBody = new AtomicReference<>();
    private final AtomicReference<String> sentKey = new AtomicReference<>();

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop(0);
        }
    }

    private AiClient serving(int status, String body) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/ocr", exchange -> {
            sentBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            sentKey.set(exchange.getRequestHeaders().getFirst("X-Internal-Key"));
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
            if (bytes.length > 0) {
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(bytes);
                }
            }
            exchange.close();
        });
        server.start();
        return new AiClient("http://127.0.0.1:" + server.getAddress().getPort(), "test-key", AiAccessHeaders.none(),
                JSON);
    }

    @Test
    void sendsTheImageAsBase64AndReturnsTheText() throws IOException {
        AiClient ai = serving(200, "{\"model\":\"ollama:qwen3.5:4b\",\"text\":\"1. 신경망\\n입력층\",\"truncated\":false}");

        AiClient.OcrResult result = ai.ocr(PNG);

        assertThat(result).isEqualTo(new AiClient.OcrResult("ollama:qwen3.5:4b", "1. 신경망\n입력층", false));
        assertThat(sentKey.get()).isEqualTo("test-key");
        JsonNode body = JSON.readTree(sentBody.get());
        assertThat(body.properties().stream().map(java.util.Map.Entry::getKey).toList()).containsExactly("image");
        assertThat(Base64.getDecoder().decode(body.get("image").asString())).isEqualTo(PNG);
    }

    @ParameterizedTest
    @ValueSource(ints = {401, 413, 422, 503})
    void errorResponsesAreUnavailable(int status) throws IOException {
        AiClient ai = serving(status, "{\"detail\":\"ocr unavailable\"}");
        assertThatThrownBy(() -> ai.ocr(PNG)).isInstanceOf(AiUnavailableException.class);
    }

    @Test
    void brokenBodiesAreUnavailable() throws IOException {
        for (String body : List.of("not json", "{}", "{\"model\":\"\",\"text\":\"a\",\"truncated\":false}",
                "{\"model\":\"m\",\"text\":null,\"truncated\":false}",
                "{\"model\":\"m\",\"text\":\"" + "가".repeat(8001) + "\",\"truncated\":false}")) {
            AiClient ai = serving(200, body);
            assertThatThrownBy(() -> ai.ocr(PNG)).as(body.length() > 60 ? "too long" : body)
                    .isInstanceOf(AiUnavailableException.class);
            server.stop(0);
        }
    }

    @Test
    void unreachableServerIsUnavailable() {
        AiClient ai = new AiClient("http://127.0.0.1:9", "test-key", AiAccessHeaders.none(), JSON);
        assertThatThrownBy(() -> ai.ocr(PNG)).isInstanceOf(AiUnavailableException.class);
    }
}
