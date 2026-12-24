package graal.systems.ai;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

/** A chunk found by a search, with its cosine similarity ({@code score}, between -1 and 1). */
public record RagHit(String chunkId, String documentId, String title, String source, int ordinal, String content,
                     double score) {
}
