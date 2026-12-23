package graal.systems.ai.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ChunkerTest {

    @Test
    @DisplayName("a short text fits in one chunk; a long one is cut at sentences, with overlap, without losing a word")
    void splitsOnSentencesWithOverlap() {
        assertThat(Chunker.split("Une phrase.", 1000, 100)).containsExactly("Une phrase.");
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < 60; i++) {
            text.append("Sentence number ").append(i).append(" of the test document. ");
        }
        List<String> chunks = Chunker.split(text.toString(), 300, 60);
        assertThat(chunks.size()).isGreaterThan(5);
        for (String chunk : chunks) {
            assertThat(chunk.length()).isLessThanOrEqualTo(300);
        }
        assertThat(chunks.getFirst()).endsWith(".");
        for (int i = 0; i < 60; i++) {
            String sentence = "Sentence number " + i + " of the test document.";
            assertThat(chunks.stream().anyMatch(c -> c.contains(sentence))).as(sentence).isTrue();
        }
        assertThat(Chunker.split(text.toString(), 300, 60)).as("deterministic").isEqualTo(chunks);
    }

    @Test
    @DisplayName("empty, blank or null: no chunk; a word longer than a chunk does not block")
    void degenerateInputs() {
        assertThat(Chunker.split(null, 500, 50)).isEmpty();
        assertThat(Chunker.split("   \n\n  ", 500, 50)).isEmpty();
        assertThat(Chunker.split("x".repeat(1000), 200, 50)).isNotEmpty();
    }
}
