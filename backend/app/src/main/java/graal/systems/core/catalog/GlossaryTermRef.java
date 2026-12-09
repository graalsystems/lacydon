package graal.systems.core.catalog;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

/** Un terme de glossaire rattaché à une table ou une colonne : on écrit l'identifiant, on relit aussi le nom. */
public record GlossaryTermRef(String id, String name) {
}
