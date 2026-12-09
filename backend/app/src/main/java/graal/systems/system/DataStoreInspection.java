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
 * Ce que contient un magasin géré ({@code GET /datastores/{id}/inspect}, ADR 0120) : ses collections (Qdrant, Milvus),
 * index (OpenSearch) ou labels (Neo4j), lus par graal-api avec le compte en LECTURE SEULE, en TLS épinglé.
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
