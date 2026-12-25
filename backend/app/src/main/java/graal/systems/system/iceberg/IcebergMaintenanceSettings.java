package graal.systems.system.iceberg;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.time.Duration;

/**
 * Table maintenance (ADR 0135): {@code graal.iceberg.maintenance.*}.
 *
 * @param enabled          false: the routes answer 501 and nothing runs
 * @param interval         the step of the loop (one request taken per step)
 * @param concurrency      requests run at the same time by the leader, never two on the same tenant's engine
 * @param statementTimeout ceiling of one statement on the engine
 * @param lease            how long a running request stays its worker's without a heartbeat. Longer than the time
 *                         Trino takes to abandon the query of a client that died (5 minutes)
 * @param engineWait       a request that never found a running engine fails after this long
 * @param engineRetry      delay before looking again for a running engine
 * @param conflictRetry    delay before running again an operation that lost a commit race
 * @param maxTakeovers     beyond that many lost workers, the request fails
 * @param historyRetention how long a finished request is kept; zero: for ever
 */
public record IcebergMaintenanceSettings(boolean enabled, Duration interval, int concurrency, Duration statementTimeout,
                                         Duration lease, Duration engineWait, Duration engineRetry, Duration conflictRetry,
                                         int maxTakeovers, Duration historyRetention) {

    public IcebergMaintenanceSettings {
        if (concurrency < 1) {
            throw new IllegalArgumentException("graal.iceberg.maintenance.concurrency: at least 1, got " + concurrency);
        }
        if (historyRetention.isNegative()) {
            throw new IllegalArgumentException("graal.iceberg.maintenance.history-retention-days: 0 or more");
        }
        if (statementTimeout.toSeconds() < 1 || lease.toSeconds() < 3 || interval.toMillis() < 1) {
            throw new IllegalArgumentException("graal.iceberg.maintenance: statement-timeout, lease and interval must be positive");
        }
    }

    /** The default values (those of {@code application.yml}). */
    public static IcebergMaintenanceSettings defaults() {
        return new IcebergMaintenanceSettings(true, Duration.ofSeconds(10), 4, Duration.ofHours(1), Duration.ofMinutes(10),
                Duration.ofHours(24), Duration.ofMinutes(1), Duration.ofSeconds(30), 3,
                Duration.ofDays(180));
    }
}
