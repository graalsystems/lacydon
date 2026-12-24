// SPDX-License-Identifier: Apache-2.0
package graal.systems.system;

import java.time.Instant;

/**
 * A logical date of a {@link Backfill}: {@value #PENDING}, {@value #LAUNCHED} (a run exists,
 * {@code runId}), then {@value #SUCCEEDED} or {@value #FAILED}; or {@value #CANCELLED}.
 */
public record BackfillItem(String backfillId, String tenantId, String kind, String targetId, Instant logicalDate,
                           String status, String runId, String infrastructureId, String deviceId) {

    public static final String PENDING = "pending";
    public static final String LAUNCHED = "launched";
    public static final String SUCCEEDED = "succeeded";
    public static final String FAILED = "failed";
    public static final String CANCELLED = "cancelled";
}
