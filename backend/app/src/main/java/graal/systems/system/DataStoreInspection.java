package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What a managed store contains ({@code GET /datastores/{id}/inspect}, ADR 0120): its collections (Qdrant,
 * Milvus),
 * indices (OpenSearch) or labels (Neo4j), read by graal-api with the READ-ONLY account, with pinned TLS.
 */
@Data
public class DataStoreInspection implements Serializable {
    private String engine;
    private List<Entry> objects = new ArrayList<>();
    private boolean truncated;
    private long elapsedMs;

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Entry implements Serializable {
        private String name;
        /** {@code collection}, {@code index}, {@code label}, {@code relationship}. */
        private String kind;
        private Map<String, Object> properties = new LinkedHashMap<>();
    }
}
