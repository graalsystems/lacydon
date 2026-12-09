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
    @DisplayName("un texte court tient en un morceau ; un long se coupe aux phrases, avec recouvrement, sans perdre de mot")
    void splitsOnSentencesWithOverlap() {
        assertThat(Chunker.split("Une phrase.", 1000, 100)).containsExactly("Une phrase.");
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < 60; i++) {
            text.append("Phrase numéro ").append(i).append(" du document de test. ");
        }
        List<String> chunks = Chunker.split(text.toString(), 300, 60);
        assertThat(chunks.size()).isGreaterThan(5);
        for (String chunk : chunks) {
            assertThat(chunk.length()).isLessThanOrEqualTo(300);
        }
        assertThat(chunks.getFirst()).endsWith(".");
        for (int i = 0; i < 60; i++) {
            String sentence = "Phrase numéro " + i + " du document de test.";
            assertThat(chunks.stream().anyMatch(c -> c.contains(sentence))).as(sentence).isTrue();
        }
        assertThat(Chunker.split(text.toString(), 300, 60)).as("déterministe").isEqualTo(chunks);
    }

    @Test
    @DisplayName("vide, blanc ou nul : aucun morceau ; un mot plus long qu'un morceau ne bloque pas")
    void degenerateInputs() {
        assertThat(Chunker.split(null, 500, 50)).isEmpty();
        assertThat(Chunker.split("   \n\n  ", 500, 50)).isEmpty();
        assertThat(Chunker.split("x".repeat(1000), 200, 50)).isNotEmpty();
    }
}
