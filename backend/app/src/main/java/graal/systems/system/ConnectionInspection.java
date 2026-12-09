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
 * F1.8 (lot L07) : ce qu'il y a derrière une connexion. Sans {@code object} : la liste des objets
 * (tables et vues d'une base, entrées d'un dossier). Avec : le schéma inféré de l'objet et un
 * aperçu de ses premières lignes ({@code limit}, 100 au plus).
 */
@Data
public class ConnectionInspection implements Serializable {

    private String object;
    private String format;
    private List<Entry> objects = new ArrayList<>();
    private List<Column> columns = new ArrayList<>();
    private List<List<Object>> rows = new ArrayList<>();
    private boolean truncated;
    private long elapsedMs;

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Entry implements Serializable {
        private String name;
        /** {@code table}, {@code view}, {@code file}, {@code directory}, {@code database} (métastore Hive, ADR 0106). */
        private String kind;
        private Long size;
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Column implements Serializable {
        private String name;
        private String type;
        private Boolean nullable;
    }
}
