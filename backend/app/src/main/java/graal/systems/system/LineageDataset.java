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
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * A dataset seen by lineage (F5.5, lot L07): its OpenLineage name ({@code namespace} +
 * {@code name}, OpenLineage naming convention), its last known schema, the last run that read
 * or wrote it, and the quality status of the last run that WROTE it.
 */
@Data
public class LineageDataset implements Serializable {
    private String namespace;
    private String name;
    private List<Field> fields = new ArrayList<>();
    private String lastRunId;
    private String lastJobId;
    private String lastProjectId;
    private String qualityStatus;
    private Instant lastSeen;

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Field implements Serializable {
        private String name;
        private String type;
    }
}
