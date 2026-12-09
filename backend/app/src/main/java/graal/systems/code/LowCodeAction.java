package graal.systems.code;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

/**
 * Une action applicable à un DAG par {@code POST /tasks/actions} : {@code verify} (schéma et
 * compatibilité des frameworks) ou {@code code} (archive du code généré). Ce sont les deux valeurs de
 * l'{@code ActionType} du service low-code.
 */
public record LowCodeAction(String type, String description) {
}
