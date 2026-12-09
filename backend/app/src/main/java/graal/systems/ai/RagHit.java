package graal.systems.ai;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

/** Un morceau retrouvé par une recherche, avec sa similarité cosinus ({@code score}, entre -1 et 1). */
public record RagHit(String chunkId, String documentId, String title, String source, int ordinal, String content,
                     double score) {
}
