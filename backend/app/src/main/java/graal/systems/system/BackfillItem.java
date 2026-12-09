// SPDX-License-Identifier: Apache-2.0
package graal.systems.system;

import java.time.Instant;

/**
 * Une date logique d'un {@link Backfill} : {@value #PENDING}, {@value #LAUNCHED} (un run existe,
 * {@code runId}), puis {@value #SUCCEEDED} ou {@value #FAILED} ; ou {@value #CANCELLED}.
 */
public record BackfillItem(String backfillId, String tenantId, String kind, String targetId, Instant logicalDate,
                           String status, String runId, String infrastructureId, String deviceId) {

    public static final String PENDING = "pending";
    public static final String LAUNCHED = "launched";
    public static final String SUCCEEDED = "succeeded";
    public static final String FAILED = "failed";
    public static final String CANCELLED = "cancelled";
}
