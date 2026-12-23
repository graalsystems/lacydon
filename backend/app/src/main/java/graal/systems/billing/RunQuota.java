package graal.systems.billing;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

/**
 * The CPU ceiling of the runs namespace, read from its ResourceQuota (ADR 0089, decision 4: the subscription
 * unit is the
 * vCPU of this quota). {@code status} is {@code ok} when {@code hardVcpu} is known, otherwise the reason:
 * {@code forbidden} (graal-api is not allowed to read ResourceQuotas — an infrastructure action), {@code absent}
 * (no CPU ResourceQuota), {@code no_infrastructure}, {@code error}, {@code unavailable} (reader turned off).
 */
public record RunQuota(String namespace, String status, String key, Double hardVcpu, Double usedVcpu) {

    public static final String OK = "ok";
    public static final String UNAVAILABLE = "unavailable";

    public static RunQuota unavailable() {
        return new RunQuota(null, UNAVAILABLE, null, null, null);
    }
}
