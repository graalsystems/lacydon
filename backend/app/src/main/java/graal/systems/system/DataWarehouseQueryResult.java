package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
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
 * Une PAGE de résultat d'une requête sur un entrepôt : les colonnes (nom, type du moteur), les
 * lignes (une liste de valeurs par ligne, dans l'ordre des colonnes), la page rendue et sa taille.
 * {@code truncated} dit qu'il reste des lignes après cette page : la console l'affiche au lieu de
 * laisser croire à un total.
 */
@Data
public class DataWarehouseQueryResult implements Serializable {

    private List<Column> columns = new ArrayList<>();
    private List<List<Object>> rows = new ArrayList<>();
    private boolean truncated;
    private int page;
    private int size;
    private long elapsedMs;

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Column implements Serializable {
        private String name;
        private String type;
    }
}
