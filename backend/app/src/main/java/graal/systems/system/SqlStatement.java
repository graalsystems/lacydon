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
 * A READ SQL statement, already classified (ADR 0020 §5: {@code POST /datawarehouses/{id}/queries}
 * is read-only). Produced by the domain's {@code ReadOnlySqlClassifier}; engine adapters
 * never receive unclassified raw SQL.
 *
 * @param kind    the family of the statement
 * @param sql     the text to execute (comments removed, without final {@code ;}) — for
 *                {@link Kind#EXPLAIN}, the whole statement ({@code EXPLAIN …})
 * @param inner   for {@link Kind#EXPLAIN}: the explained query; otherwise {@code null}
 * @param table   for {@link Kind#SHOW_COLUMNS}: the table name, split (1 to 3 parts, without
 *                quotes); otherwise empty
 * @param like    for {@link Kind#SHOW_TABLES}: the optional {@code LIKE} pattern, without apostrophes
 */
public record SqlStatement(Kind kind, String sql, String inner, List<String> table, String like) {

    public enum Kind {
        /** {@code SELECT}, {@code WITH … SELECT}, {@code VALUES}, {@code TABLE t}. */
        SELECT,
        /** {@code SHOW TABLES [LIKE 'pattern']} — on the warehouse schema, never another. */
        SHOW_TABLES,
        /** {@code SHOW COLUMNS FROM t}, {@code DESCRIBE t}, {@code DESC t}. */
        SHOW_COLUMNS,
        /** {@code EXPLAIN [(options)] <read>} — never {@code EXPLAIN ANALYZE}, which EXECUTES. */
        EXPLAIN
    }

    public SqlStatement {
        table = table == null ? List.of() : List.copyOf(table);
    }
}
