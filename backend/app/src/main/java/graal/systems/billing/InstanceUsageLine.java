package graal.systems.billing;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.time.Instant;

/**
 * Une ligne d'usage {@code INSTANCE} de {@code s_billing.usage}, avec ses dimensions de rattachement (ADR 0089) :
 * {@code quantity} minutes d'instance de {@code instanceType} ({@code instances} instances × la durée), datée de la fin
 * de ce qu'elle facture ({@code RunUsage} : fin du run ; {@code UsagePeriods} : fin de la période − 1 ms).
 *
 * @param instances la dimension {@code instances} (1 si absente : espace, endpoint)
 */
public record InstanceUsageLine(String tenantId, String projectId, String runId, String workspaceId, String endpointId,
                                String instanceType, long quantity, int instances, Instant created) {

    /** La durée couverte, en minutes : {@code quantity ÷ instances}. */
    public double minutes() {
        return (double) this.quantity / Math.max(1, this.instances);
    }
}
