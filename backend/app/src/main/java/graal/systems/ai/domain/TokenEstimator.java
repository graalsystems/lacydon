package graal.systems.ai.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.util.List;
import java.util.Map;

/**
 * An estimate of the tokens of a text, when the upstream does not return its {@code usage} (or BEFORE
 * the call, to reserve the budget): one token for four characters, rounded up, plus four
 * structure tokens per message. That is the order of magnitude of BPE tokenizers on French and
 * English; reconciliation, after the call, takes the upstream's count when it exists.
 */
public final class TokenEstimator {

    private TokenEstimator() {
    }

    public static int ofText(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        return (text.length() + 3) / 4;
    }

    /** The messages of an OpenAI conversation: text content, or {@code {type:text,text}} parts. */
    public static int ofMessages(List<Map<String, Object>> messages) {
        int total = 0;
        for (Map<String, Object> message : messages) {
            total += 4 + ofText(textOf(message.get("content")));
        }
        return total;
    }

    @SuppressWarnings("unchecked")
    static String textOf(Object content) {
        if (content instanceof String s) {
            return s;
        }
        if (content instanceof List<?> parts) {
            StringBuilder out = new StringBuilder();
            for (Object part : parts) {
                if (part instanceof Map<?, ?> map && map.get("text") instanceof String text) {
                    out.append(text);
                }
            }
            return out.toString();
        }
        return "";
    }
}
