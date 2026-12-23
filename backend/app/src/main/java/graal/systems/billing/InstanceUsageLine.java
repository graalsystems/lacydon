package graal.systems.billing;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.time.Instant;

/**
 * An {@code INSTANCE} usage line of {@code s_billing.usage}, with its attribution dimensions (ADR 0089):
 * {@code quantity} instance minutes of {@code instanceType} ({@code instances} instances × the duration), dated
 * at the end of what it bills ({@code RunUsage}: end of the run; {@code UsagePeriods}: end of the period − 1
 * ms).
 *
 * @param instances the {@code instances} dimension (1 if absent: workspace, endpoint)
 */
public record InstanceUsageLine(String tenantId, String projectId, String runId, String workspaceId, String endpointId,
                                String instanceType, long quantity, int instances, Instant created) {

    /** The covered duration, in minutes: {@code quantity ÷ instances}. */
    public double minutes() {
        return (double) this.quantity / Math.max(1, this.instances);
    }
}
