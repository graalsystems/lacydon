package graal.systems.ai;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

/** Un morceau de document et son vecteur. */
public record RagChunk(String id, String tenantId, String indexId, String documentId, int ordinal, String content,
                       float[] embedding) {
}
