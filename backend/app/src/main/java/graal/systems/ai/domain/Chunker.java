package graal.systems.ai.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.util.ArrayList;
import java.util.List;

/**
 * The splitting of a document into chunks of at most {@code size} characters, which overlap by
 * {@code overlap} characters: the cut is preferably made at the end of a paragraph, then of a sentence, then at
 * a space, never in the middle of a word when it can be avoided. Deterministic: the same text gives the
 * same chunks (reindexing changes nothing).
 */
public final class Chunker {

    private Chunker() {
    }

    public static List<String> split(String text, int size, int overlap) {
        List<String> chunks = new ArrayList<>();
        if (text == null) {
            return chunks;
        }
        String normalized = text.replace("\r\n", "\n").replace('\r', '\n').replaceAll("[ \\t\\x0B\\f]+", " ").replaceAll("\n{3,}", "\n\n").strip();
        if (normalized.isEmpty()) {
            return chunks;
        }
        int max = Math.max(100, size);
        int back = Math.max(0, Math.min(overlap, max / 2));
        int start = 0;
        while (start < normalized.length()) {
            int end = Math.min(normalized.length(), start + max);
            if (end < normalized.length()) {
                int cut = lastBoundary(normalized, start + max / 2, end);
                if (cut > start) {
                    end = cut;
                }
            }
            String chunk = normalized.substring(start, end).strip();
            if (!chunk.isEmpty()) {
                chunks.add(chunk);
            }
            if (end >= normalized.length()) {
                break;
            }
            int next = end - back;
            if (next <= start) {
                next = end;
            }
            // resume at the start of a word
            while (next < end && next > 0 && !Character.isWhitespace(normalized.charAt(next - 1))) {
                next++;
            }
            start = next;
        }
        return chunks;
    }

    /** The best cut in [from, to): paragraph, otherwise end of sentence, otherwise space. */
    static int lastBoundary(String text, int from, int to) {
        int paragraph = text.lastIndexOf("\n\n", to - 1);
        if (paragraph >= from) {
            return paragraph + 2;
        }
        for (int i = to - 1; i >= from; i--) {
            char c = text.charAt(i);
            if ((c == '.' || c == '!' || c == '?' || c == '\n') && i + 1 < text.length() && Character.isWhitespace(text.charAt(i + 1))) {
                return i + 1;
            }
        }
        int space = text.lastIndexOf(' ', to - 1);
        return space >= from ? space + 1 : -1;
    }
}
