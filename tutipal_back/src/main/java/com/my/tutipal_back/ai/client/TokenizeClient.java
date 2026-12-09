package com.my.tutipal_back.ai.client;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * RAG hybrid search: Spring -> FastAPI POST /v1/tokenize (Kiwi morpheme tokens for BM25, docs/AI_WORKFLOW_CONTRACT.md).
 * <pre>
 * {"texts": ["…", …]}                      1..64 texts, each at most 4000 chars
 * 200 {"tokenizer": "kiwi-…", "tokens": [["…", …], …]}   same order and length as texts
 * </pre>
 * Tokens come back normalised (eval rules, lowercase Latin, stopwords removed); Spring stores and compares them as
 * they are. Every failure is a {@link TokenizeUnavailableException} with a reason code only, so callers fall back
 * (search: cosine candidates only; indexing: chunk stored without tokens, filled later by the backfill).
 * The timeout bounds the whole exchange including the body, like {@link RerankClient}.
 */
public class TokenizeClient {

    public static final int MAX_TEXTS = 64;
    public static final int MAX_TEXT_CHARS = 4000;
    /** material_chunks.bm25_tokenizer VARCHAR(100). */
    public static final int MAX_TOKENIZER_CHARS = 100;
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(1);
    /** 64 texts x 4000 chars of Korean come back as at most a few hundred KB of tokens; far more is a contract breach. */
    private static final int MAX_RESPONSE_BYTES = 4 * 1024 * 1024;

    /** Tokens per input text, in input order, and the tokenizer version that produced them. */
    public record Result(String tokenizer, List<List<String>> tokens) {
        public Result {
            tokens = List.copyOf(tokens);
        }
    }

    private final URI endpoint;
    private final String internalKey;
    private final AiAccessHeaders access;
    private final HttpClient http;
    private final JsonMapper json = JsonMapper.builder().build();

    public TokenizeClient(String baseUrl, String internalKey, AiAccessHeaders access) {
        this.endpoint = baseUrl == null || baseUrl.isBlank() ? null
                : URI.create(stripSlash(baseUrl.strip()) + "/v1/tokenize");
        this.internalKey = internalKey == null ? "" : internalKey;
        this.access = Objects.requireNonNull(access, "access");
        // HTTP/1.1: uvicorn refuses the JDK's default HTTP/2 upgrade attempt (same as AiClient / RerankClient)
        this.http = endpoint == null ? null : HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(CONNECT_TIMEOUT)
                .build();
    }

    public boolean isConfigured() {
        return endpoint != null;
    }

    /**
     * Tokens of {@code texts} (1..64). Texts longer than 4000 chars are cut (surrogate pairs kept whole) before
     * sending: BM25 then indexes the head of such a chunk only, which the chunkers (at most ~1,500 chars) never hit.
     */
    public Result tokenize(List<String> texts, Duration timeout) {
        if (texts.isEmpty() || texts.size() > MAX_TEXTS) {
            throw new IllegalArgumentException("tokenize takes 1.." + MAX_TEXTS + " texts");
        }
        if (endpoint == null) {
            throw new TokenizeUnavailableException("unconfigured");
        }
        List<String> sent = texts.stream().map(t -> cut(t, MAX_TEXT_CHARS)).toList();
        HttpRequest request = access.addTo(HttpRequest.newBuilder(endpoint))   // PT-110 Access token, if any
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .header("X-Internal-Key", internalKey)
                .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(Map.of("texts", sent))))
                .build();
        HttpResponse<byte[]> response = send(request, timeout);
        if (response.statusCode() != 200) {
            throw new TokenizeUnavailableException("status");
        }
        return parse(response.body(), texts.size());
    }

    private HttpResponse<byte[]> send(HttpRequest request, Duration timeout) {
        CompletableFuture<HttpResponse<byte[]>> future = http.sendAsync(request, info -> {
            OptionalLong length = info.headers().firstValueAsLong("Content-Length");
            if (length.isPresent() && length.getAsLong() > MAX_RESPONSE_BYTES) {
                return HttpResponse.BodySubscribers.replacing(null);
            }
            return new RerankClient.LimitedBody(MAX_RESPONSE_BYTES);
        });
        try {
            return future.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            throw new TokenizeUnavailableException("timeout");
        } catch (InterruptedException e) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new TokenizeUnavailableException("interrupted");
        } catch (ExecutionException e) {
            throw new TokenizeUnavailableException(e.getCause() instanceof HttpTimeoutException ? "timeout" : "connect");
        }
    }

    private Result parse(byte[] body, int expected) {
        if (body == null || body.length == 0 || body.length > MAX_RESPONSE_BYTES) {
            throw new TokenizeUnavailableException("body");
        }
        JsonNode root;
        try {
            root = json.readTree(body);
        } catch (JacksonException e) {
            throw new TokenizeUnavailableException("body");
        }
        if (root == null || !root.isObject()) {
            throw new TokenizeUnavailableException("body");
        }
        JsonNode tokenizer = root.get("tokenizer");
        if (tokenizer == null || !tokenizer.isString() || tokenizer.stringValue().isBlank()
                || tokenizer.stringValue().length() > MAX_TOKENIZER_CHARS) {
            throw new TokenizeUnavailableException("version");
        }
        JsonNode lists = root.get("tokens");
        if (lists == null || !lists.isArray()) {
            throw new TokenizeUnavailableException("body");
        }
        if (lists.size() != expected) {
            throw new TokenizeUnavailableException("size");
        }
        List<List<String>> out = new ArrayList<>(expected);
        for (JsonNode list : lists) {
            if (!list.isArray()) {
                throw new TokenizeUnavailableException("body");
            }
            List<String> tokens = new ArrayList<>(list.size());
            for (JsonNode token : list) {
                if (!token.isString() || token.stringValue().isEmpty()) {
                    throw new TokenizeUnavailableException("body");
                }
                tokens.add(token.stringValue());
            }
            out.add(List.copyOf(tokens));
        }
        return new Result(tokenizer.stringValue(), out);
    }

    /** Cut to {@code max} chars without splitting a surrogate pair. */
    static String cut(String text, int max) {
        if (text.length() <= max) {
            return text;
        }
        int end = Character.isHighSurrogate(text.charAt(max - 1)) ? max - 1 : max;
        return text.substring(0, end);
    }

    private static String stripSlash(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }
}
