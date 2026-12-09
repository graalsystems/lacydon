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
 * Le graphe de lignage autour d'un jeu (F5.5) : jeux et jobs en nœuds, lectures et écritures en
 * arêtes, et le lignage COLONNE par colonne entre les jeux du graphe.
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
