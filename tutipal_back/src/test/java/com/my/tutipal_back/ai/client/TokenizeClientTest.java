package com.my.tutipal_back.ai.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.sun.net.httpserver.HttpServer;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Spring -> FastAPI POST /v1/tokenize (frozen interface: {"texts"} 1..64 x &le; 4000 chars ->
 * {"tokenizer", "tokens"} same order and length). Every failure is a TokenizeUnavailableException with a reason code.
 */
class TokenizeClientTest {

    private static final String KEY = "test-key";
    private static final Duration TIMEOUT = Duration.ofSeconds(2);

    private final JsonMapper json = JsonMapper.builder().build();
    private final AtomicReference<String> path = new AtomicReference<>();
    private final AtomicReference<String> key = new AtomicReference<>();
    private final AtomicReference<String> body = new AtomicReference<>();
    private HttpServer server;

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop(0);
        }
    }

    private String serving(int status, String responseBody, long delayMillis) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            path.set(exchange.getRequestURI().getPath());
            key.set(exchange.getRequestHeaders().getFirst("X-Internal-Key"));
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            if (delayMillis > 0) {
                try {
                    Thread.sleep(delayMillis);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            byte[] bytes = responseBody.getBytes(StandardCharsets.UTF_8);
            try {
                exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
                if (bytes.length > 0) {
                    try (OutputStream out = exchange.getResponseBody()) {
                        out.write(bytes);
                    }
                }
            } catch (IOException ignored) {
                // client gave up
            }
        });
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/";
    }

    private TokenizeClient client(String url) {
        return new TokenizeClient(url, KEY, AiAccessHeaders.none());
    }

    @Test
    void sendsTextsWithInternalKeyAndParsesTokensInOrder() throws IOException {
        String url = serving(200, "{\"tokenizer\":\"kiwi-0.25.1-m0.25.0-r1\",\"tokens\":[[\"큐\",\"스택\"],[]]}", 0);

        TokenizeClient.Result result = client(url).tokenize(List.of("큐와 스택", "그리고"), TIMEOUT);

        assertThat(path.get()).isEqualTo("/v1/tokenize");
        assertThat(key.get()).isEqualTo(KEY);
        JsonNode sent = json.readTree(body.get());
        assertThat(sent.properties()).hasSize(1);
        assertThat(sent.get("texts")).hasSize(2);
        assertThat(sent.get("texts").get(0).stringValue()).isEqualTo("큐와 스택");
        assertThat(result.tokenizer()).isEqualTo("kiwi-0.25.1-m0.25.0-r1");
        assertThat(result.tokens()).containsExactly(List.of("큐", "스택"), List.of());
    }

    @Test
    void tokensAreKeptAsReceivedWithoutRenormalising() throws IOException {
        String url = serving(200, "{\"tokenizer\":\"t\",\"tokens\":[[\"Java\",\"하다\",\"java\"]]}", 0);

        assertThat(client(url).tokenize(List.of("x"), TIMEOUT).tokens().getFirst())
                .containsExactly("Java", "하다", "java");
    }

    @Test
    void textsLongerThan4000CharsAreCutWithoutSplittingSurrogates() throws IOException {
        String url = serving(200, "{\"tokenizer\":\"t\",\"tokens\":[[]]}", 0);
        String text = "a".repeat(3999) + "😀" + "b".repeat(10);

        client(url).tokenize(List.of(text), TIMEOUT);

        assertThat(json.readTree(body.get()).get("texts").get(0).stringValue()).hasSize(3999);
    }

    @Test
    void refusesMoreThan64OrNoTexts() {
        TokenizeClient client = client("http://127.0.0.1:9/");
        assertThatThrownBy(() -> client.tokenize(Collections.nCopies(65, "x"), TIMEOUT))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> client.tokenize(List.of(), TIMEOUT)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void unconfiguredWithoutBaseUrl() {
        TokenizeClient client = client(" ");
        assertThat(client.isConfigured()).isFalse();
        assertThatThrownBy(() -> client.tokenize(List.of("x"), TIMEOUT))
                .isInstanceOf(TokenizeUnavailableException.class).extracting("reason").isEqualTo("unconfigured");
    }

    @ParameterizedTest
    @ValueSource(ints = {400, 401, 422, 500, 503})
    void nonOkStatusIsUnavailable(int status) throws IOException {
        String url = serving(status, "{\"detail\":\"tokenize unavailable\"}", 0);

        assertThatThrownBy(() -> client(url).tokenize(List.of("x"), TIMEOUT))
                .isInstanceOf(TokenizeUnavailableException.class).extracting("reason").isEqualTo("status");
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{\"tokenizer\":\"t\",\"tokens\":[[\"a\"],[\"b\"]]}",
        "{\"tokenizer\":\"t\",\"tokens\":[]}"})
    void wrongNumberOfTokenListsIsSize(String response) throws IOException {
        String url = serving(200, response, 0);

        assertThatThrownBy(() -> client(url).tokenize(List.of("x"), TIMEOUT))
                .isInstanceOf(TokenizeUnavailableException.class).extracting("reason").isEqualTo("size");
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{\"tokens\":[[\"a\"]]}",
        "{\"tokenizer\":\"\",\"tokens\":[[\"a\"]]}",
        "{\"tokenizer\":7,\"tokens\":[[\"a\"]]}"})
    void missingOrBadTokenizerIsVersion(String response) throws IOException {
        String url = serving(200, response, 0);

        assertThatThrownBy(() -> client(url).tokenize(List.of("x"), TIMEOUT))
                .isInstanceOf(TokenizeUnavailableException.class).extracting("reason").isEqualTo("version");
    }

    @Test
    void tokenizerLongerThanTheColumnIsVersion() throws IOException {
        String url = serving(200, "{\"tokenizer\":\"" + "v".repeat(101) + "\",\"tokens\":[[\"a\"]]}", 0);

        assertThatThrownBy(() -> client(url).tokenize(List.of("x"), TIMEOUT))
                .isInstanceOf(TokenizeUnavailableException.class).extracting("reason").isEqualTo("version");
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "not json",
        "[]",
        "{\"tokenizer\":\"t\"}",
        "{\"tokenizer\":\"t\",\"tokens\":[\"a\"]}",
        "{\"tokenizer\":\"t\",\"tokens\":[[1]]}",
        "{\"tokenizer\":\"t\",\"tokens\":[[\"\"]]}"})
    void malformedBodyIsBody(String response) throws IOException {
        String url = serving(200, response, 0);

        assertThatThrownBy(() -> client(url).tokenize(List.of("x"), TIMEOUT))
                .isInstanceOf(TokenizeUnavailableException.class).extracting("reason").isEqualTo("body");
    }

    @Test
    void slowResponseIsTimeout() throws IOException {
        String url = serving(200, "{\"tokenizer\":\"t\",\"tokens\":[[]]}", 1500);

        assertThatThrownBy(() -> client(url).tokenize(List.of("x"), Duration.ofMillis(200)))
                .isInstanceOf(TokenizeUnavailableException.class).extracting("reason").isEqualTo("timeout");
    }

    @Test
    void refusedConnectionIsConnect() throws IOException {
        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        TokenizeClient client = client("http://127.0.0.1:" + port);

        assertThatThrownBy(() -> client.tokenize(List.of("x"), TIMEOUT))
                .isInstanceOf(TokenizeUnavailableException.class).extracting("reason").isEqualTo("connect");
    }

    @Test
    void exceptionMessageCarriesOnlyTheReason() throws IOException {
        String url = serving(500, "{\"detail\":\"SECRET\"}", 0);

        assertThatThrownBy(() -> client(url).tokenize(List.of("SECRET-TEXT"), TIMEOUT))
                .hasMessage("tokenize unavailable: status");
    }
}
