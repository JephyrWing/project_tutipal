package com.my.tutipal_back.ai.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpServer;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * PT-88: only grading requests carry purpose "grade" on /v1/chat; other calls keep the old body.
 * A pre-PT-88 FastAPI answers 422 to the unknown field, so grading retries once without it.
 */
class AiClientGradePurposeTest {

    private static final List<AiClient.Message> HI = List.of(new AiClient.Message("user", "hi"));

    private final JsonMapper json = JsonMapper.builder().build();
    private final List<String> bodies = new CopyOnWriteArrayList<>();
    /** Status per request, in order; 200 once the queue is empty. */
    private final Deque<Integer> statuses = new ArrayDeque<>();
    private HttpServer server;
    private AiClient ai;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat", exchange -> {
            bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            Integer queued;
            synchronized (statuses) {
                queued = statuses.poll();
            }
            int status = queued == null ? 200 : queued;
            byte[] out = status == 200 ? "{\"delta\":\"{}\"}\n".getBytes(StandardCharsets.UTF_8)
                    : "{\"detail\":[]}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, 0);
            try (OutputStream stream = exchange.getResponseBody()) {
                stream.write(out);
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

    private JsonNode sent(int index) {
        return json.readTree(bodies.get(index));
    }

    @Test
    void completeGradeSendsGradePurposeInJsonMode() {
        assertThat(ai.completeGrade("rules", HI)).isEqualTo("{}");

        assertThat(bodies).hasSize(1);
        assertThat(sent(0).path("purpose").asString()).isEqualTo("grade");
        assertThat(sent(0).path("json_mode").booleanValue()).isTrue();
        assertThat(sent(0).path("system").asString()).isEqualTo("rules");
        assertThat(sent(0).has("model")).isFalse();
    }

    @Test
    void completeAndChatStreamDoNotSendPurpose() {
        ai.complete("rules", HI, true);
        assertThat(sent(0).has("purpose")).isFalse();

        ai.chatStream("rules", HI, d -> { });
        assertThat(sent(1).has("purpose")).isFalse();
    }

    @Test
    void purposeRejectedWith422IsRetriedOnceWithThePlainBody() {
        statuses.add(422);

        assertThat(ai.completeGrade("rules", HI)).isEqualTo("{}");

        assertThat(bodies).hasSize(2);
        assertThat(sent(0).path("purpose").asString()).isEqualTo("grade");
        assertThat(sent(1).has("purpose")).isFalse();
        assertThat(sent(1).path("json_mode").booleanValue()).isTrue();
        assertThat(sent(1).path("system").asString()).isEqualTo("rules");
    }

    @Test
    void secondRejectionFailsLikeBeforeWithoutAThirdRequest() {
        statuses.add(422);
        statuses.add(422);

        assertThatThrownBy(() -> ai.completeGrade("rules", HI))
                .isInstanceOfSatisfying(AiUnavailableException.class, e -> assertThat(e.isAfterOutput()).isFalse());
        assertThat(bodies).hasSize(2);
    }

    @Test
    void serverErrorIsNotRetried() {
        statuses.add(500);

        assertThatThrownBy(() -> ai.completeGrade("rules", HI))
                .isInstanceOfSatisfying(AiUnavailableException.class, e -> assertThat(e.isAfterOutput()).isFalse());
        assertThat(bodies).hasSize(1);
    }

    @Test
    void plainComplete422IsNotRetried() {
        statuses.add(422);

        assertThatThrownBy(() -> ai.complete("rules", HI, true)).isInstanceOf(AiUnavailableException.class);
        assertThat(bodies).hasSize(1);
    }
}
