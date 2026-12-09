package com.my.tutipal_back.rag.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Material slots of the tutor prompt (tutipal.rag.context). Packing itself (1,500 chars per item, 5,300 total) is the
 * fixed eval contract in {@code RagContextPacker}; only the number of slots is a setting.
 *
 * @param maxItems final k of the search. Clamped to 1..5 (FastAPI /v1/agent/chat materials[] limit)
 */
@ConfigurationProperties("tutipal.rag.context")
public record RagContextProperties(int maxItems) {

    public static final int MAX_ITEMS = 5;

    public RagContextProperties {
        maxItems = Math.clamp(maxItems, 1, MAX_ITEMS);
    }

    /** The adopted value (k = 5). */
    public static RagContextProperties defaults() {
        return new RagContextProperties(MAX_ITEMS);
    }
}
