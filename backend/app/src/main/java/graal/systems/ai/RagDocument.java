package graal.systems.ai;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.time.Instant;
import java.util.Map;

/** Un document indexé : sa source (nom de fichier, URL, requête), son type, ses morceaux. */
public record RagDocument(String id, String tenantId, String indexId, String title, String source, String mimeType,
                          long sizeBytes, int chunkCount, Map<String, Object> metadata, Instant created) {
}
