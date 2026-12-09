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
 * Un jeu de données vu par le lignage (F5.5, lot L07) : son nom OpenLineage ({@code namespace} +
 * {@code name}, convention de nommage d'OpenLineage), son dernier schéma connu, le dernier run qui l'a
 * lu ou écrit, et le statut qualité du dernier run qui l'a ÉCRIT.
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
