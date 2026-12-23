package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

/**
 * The CPU cap of the run namespace ({@code graal.run.namespace}), read from its ResourceQuota (ADR 0089, workstream 5:
 * the subscription unit is the vCPU of that quota).
 *
 * @param namespace the namespace read
 * @param status    {@link #OK}, or the reason why {@code hardVcpu} is unknown
 * @param key       the quota key that bounds: {@code limits.cpu}, {@code requests.cpu} or {@code cpu}
 * @param hardVcpu  the cap, in vCPU (the smallest of the CPU caps of the namespace's ResourceQuotas); {@code null}
 *                  if unknown
 * @param usedVcpu  what the quota counts as allocated NOW for the same key; {@code null} if unknown
 */
public record RunNamespaceQuota(String namespace, String status, String key, Double hardVcpu, Double usedVcpu) {

    /** Cap read. */
    public static final String OK = "ok";
    /** graal-api is not allowed to read the namespace's ResourceQuotas (403): an infrastructure action. */
    public static final String FORBIDDEN = "forbidden";
    /** The namespace has no ResourceQuota that bounds CPU. */
    public static final String ABSENT = "absent";
    /** No Kubernetes infrastructure of the platform targets this namespace. */
    public static final String NO_INFRASTRUCTURE = "no_infrastructure";
    /** Read impossible for another reason (unreachable cluster…), logged. */
    public static final String ERROR = "error";

    public static RunNamespaceQuota unknown(String namespace, String status) {
        return new RunNamespaceQuota(namespace, status, null, null, null);
    }
}
