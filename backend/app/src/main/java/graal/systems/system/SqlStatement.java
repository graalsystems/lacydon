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

import java.util.List;

/**
 * Une instruction SQL de LECTURE, déjà classée (ADR 0020 §5 : {@code POST /datawarehouses/{id}/queries}
 * est en lecture seule). Produite par {@code ReadOnlySqlClassifier} du domaine ; les adaptateurs
 * de moteur ne reçoivent jamais de SQL brut non classé.
 *
 * @param kind    la famille de l'instruction
 * @param sql     le texte à exécuter (commentaires retirés, sans {@code ;} final) — pour
 *                {@link Kind#EXPLAIN}, l'instruction entière ({@code EXPLAIN …})
 * @param inner   pour {@link Kind#EXPLAIN} : la requête expliquée ; sinon {@code null}
 * @param table   pour {@link Kind#SHOW_COLUMNS} : le nom de la table, découpé (1 à 3 parties, sans
 *                guillemets) ; sinon vide
 * @param like    pour {@link Kind#SHOW_TABLES} : le motif {@code LIKE} facultatif, sans apostrophes
 */
public record SqlStatement(Kind kind, String sql, String inner, List<String> table, String like) {

    public enum Kind {
        /** {@code SELECT}, {@code WITH … SELECT}, {@code VALUES}, {@code TABLE t}. */
        SELECT,
        /** {@code SHOW TABLES [LIKE 'motif']} — sur le schéma de l'entrepôt, jamais un autre. */
        SHOW_TABLES,
        /** {@code SHOW COLUMNS FROM t}, {@code DESCRIBE t}, {@code DESC t}. */
        SHOW_COLUMNS,
        /** {@code EXPLAIN [(options)] <lecture>} — jamais {@code EXPLAIN ANALYZE}, qui EXÉCUTE. */
        EXPLAIN
    }

    public SqlStatement {
        table = table == null ? List.of() : List.copyOf(table);
    }
}
