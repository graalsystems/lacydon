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
import java.util.List;

/**
 * The lineage graph around a dataset (F5.5): datasets and jobs as nodes, reads and writes as
 * edges, and COLUMN lineage column by column between the datasets of the graph.
 */
@Data
public class LineageGraph implements Serializable {

    private List<Node> nodes = new ArrayList<>();
    private List<Edge> edges = new ArrayList<>();
    private List<ColumnEdge> columns = new ArrayList<>();

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Node implements Serializable {
        /** {@code dataset:<namespace>/<name>} ou {@code job:<id>}. */
        private String id;
        /** {@code dataset} ou {@code job}. */
        private String kind;
        private String namespace;
        private String name;
        private String projectId;
        private String qualityStatus;
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Edge implements Serializable {
        private String from;
        private String to;
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ColumnEdge implements Serializable {
        private String fromDataset;
        private String fromField;
        private String toDataset;
        private String toField;
        private String transformation;
    }
}
