package com.my.tutipal_back.rag.service;

import java.util.ArrayList;
import java.util.List;

import com.my.tutipal_back.rag.dto.RagHit;

/**
 * Packs search hits into the tutor's material slots with the eval contract (docs/PT-86_RAG_EVAL.md 28절 4항, 30절 5항):
 * rank order, at most {@link #MAX_ITEMS} items, each at most {@link #MAX_ITEM_CHARS}, total at most
 * {@link #MAX_TOTAL_CHARS} (the k = 5 budget).
 * <p>
 * The eval treats an over-budget context as a harness error; it never happened there because char800-v1 chunks stay
 * well under 1,060 chars on average (5 x 800 &lt; 5,300). Production chunkers can make longer chunks (slide-v1 up to
 * 1,500), so instead of failing: an item that does not fit whole is cut to the remaining budget when at least
 * {@link #MIN_TAIL_CHARS} remain, otherwise packing stops. Blank items are skipped and use no slot.
 * Cuts never split a surrogate pair. Pure function, no logging. Used by both tutor paths (/v1/chat and the Agent).
 */
public final class RagContextPacker {

    public static final int MAX_ITEMS = 5;
    public static final int MAX_ITEM_CHARS = 1500;
    public static final int MAX_TOTAL_CHARS = 5300;
    /** A shorter tail than this is not worth a slot (and a source line) of its own. */
    static final int MIN_TAIL_CHARS = 200;

    private RagContextPacker() {
    }

    public static List<RagHit> pack(List<RagHit> hits) {
        List<RagHit> out = new ArrayList<>();
        int total = 0;
        for (RagHit hit : hits) {
            if (out.size() == MAX_ITEMS) {
                break;
            }
            String content = hit.content();
            if (content == null || content.isBlank()) {
                continue;
            }
            content = cut(content, MAX_ITEM_CHARS);
            int room = MAX_TOTAL_CHARS - total;
            if (content.length() > room) {
                if (room < MIN_TAIL_CHARS) {
                    break;
                }
                content = cut(content, room);
            }
            total += content.length();
            out.add(new RagHit(hit.filename(), hit.page(), content, hit.similarity()));
        }
        return List.copyOf(out);
    }

    static String cut(String text, int max) {
        if (text.length() <= max) {
            return text;
        }
        int end = Character.isHighSurrogate(text.charAt(max - 1)) ? max - 1 : max;
        return text.substring(0, end);
    }
}
