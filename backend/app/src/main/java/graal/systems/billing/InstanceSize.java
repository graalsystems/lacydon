package graal.systems.billing;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

/**
 * Ce qu'UNE instance d'un type réserve sur le cluster (catalogue des types d'instance, contexte {@code system}) : ce qui
 * convertit des minutes d'instance ({@code s_billing.usage}) en vCPU × heures et Gio × heures alloués (ADR 0089).
 *
 * @param vcpus     les vCPU d'une instance
 * @param memoryGib la mémoire d'une instance, en Gio (2³⁰ octets)
 */
public record InstanceSize(double vcpus, double memoryGib) {
}
