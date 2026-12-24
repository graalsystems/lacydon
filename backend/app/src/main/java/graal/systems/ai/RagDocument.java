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

/** An indexed document: its source (file name, URL, query), its type, its chunks. */
public record RagDocument(String id, String tenantId, String indexId, String title, String source, String mimeType,
                          long sizeBytes, int chunkCount, Map<String, Object> metadata, Instant created) {
}
