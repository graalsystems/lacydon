package graal.systems.core.catalog;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

/** A glossary term attached to a table or a column: the id is written, the name is read back too. */
public record GlossaryTermRef(String id, String name) {
}
