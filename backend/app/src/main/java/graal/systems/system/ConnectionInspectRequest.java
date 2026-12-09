package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.Data;

import java.io.Serializable;

/** Le corps de {@code POST …/connections/{id}/inspect}. */
@Data
public class ConnectionInspectRequest implements Serializable {
    /** Table ({@code schéma.table} ou {@code table}), fichier ou dossier relatif au chemin de base ; absent : la liste. */
    private String object;
    /** Lignes d'aperçu, 1 à 100 (défaut 20). */
    private Integer limit;
    /** Lignes sautées avant l'aperçu, 0 à 1000 (défaut 0) ; {@code offset + limit} ≤ 1000. */
    private Integer offset;
}
