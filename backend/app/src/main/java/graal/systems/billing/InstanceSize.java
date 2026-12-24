package graal.systems.billing;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

/**
 * What ONE instance of a type reserves on the cluster (instance type catalog, {@code system} context): what
 * converts instance minutes ({@code s_billing.usage}) into allocated vCPU × hours and GiB × hours (ADR 0089).
 *
 * @param vcpus     the vCPUs of an instance
 * @param memoryGib the memory of an instance, in GiB (2³⁰ bytes)
 */
public record InstanceSize(double vcpus, double memoryGib) {
}
