package graal.systems.code;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

/**
 * An action applicable to a DAG through {@code POST /tasks/actions}: {@code verify} (schema and
 * framework compatibility) or {@code code} (archive of the generated code). These are the two values of
 * the low-code service's {@code ActionType}.
 */
public record LowCodeAction(String type, String description) {
}
