package graal.systems.system.iceberg;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.time.Duration;
import java.util.Locale;

/**
 * The purge of Iceberg catalog tables DONE BY graal-api, and not by Polaris (ADR 0117, #446):
 * {@code graal.iceberg.purge.*}.
 *
 * @param enabled         the purge loop runs on this replica (false: the requests stay queued)
 * @param interval        the step of the loop (one purge at most per step and per replica)
 * @param batchSize       keys per {@code DeleteObjects} (1 to 1000, S3 ceiling)
 * @param objectsPerSecond ceiling rate of deletions, per replica
 * @param lease           the lease of a purge in progress; renewed on each batch
 * @param maxAttempts     beyond that, the request goes {@code failed} (ERROR log, resumed by hand)
 * @param defaultPolicy   the rule of a tenant without the {@value IcebergTablePurges#POLICY_KEY} metadata
 */
public record IcebergPurgeSettings(boolean enabled, Duration interval, int batchSize, int objectsPerSecond, Duration lease,
                                   int maxAttempts, Policy defaultPolicy) {

    /** Who may request a {@code DROP TABLE … PURGE} in a tenant. */
    public enum Policy {
        /** Any identity that has the permission to delete the table ({@code /catalog/delete}). */
        ALLOWED,
        /** Only the tenant administrators ({@code /tenant/admin}); the others get 403. */
        ADMINS;

        /** {@code allowed} or {@code admins}; any other value is refused (no silent fallback). */
        public static Policy parse(String value) {
            String v = value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
            return switch (v) {
                case "", "allowed" -> ALLOWED;
                case "admins" -> ADMINS;
                default -> throw new IllegalArgumentException("unknown purge rule '" + value + "': allowed or admins (ADR 0117)");
            };
        }
    }

    public IcebergPurgeSettings {
        if (batchSize < 1 || batchSize > 1000) {
            throw new IllegalArgumentException("graal.iceberg.purge.batch-size: 1 to 1000 (DeleteObjects), got " + batchSize);
        }
        if (objectsPerSecond < 1) {
            throw new IllegalArgumentException("graal.iceberg.purge.objects-per-second: at least 1, got " + objectsPerSecond);
        }
        if (maxAttempts < 1) {
            throw new IllegalArgumentException("graal.iceberg.purge.max-attempts: at least 1, got " + maxAttempts);
        }
    }

    /** The default values (those of {@code application.yml}). */
    public static IcebergPurgeSettings defaults() {
        return new IcebergPurgeSettings(true, Duration.ofSeconds(5), 500, 500, Duration.ofMinutes(10), 5, Policy.ALLOWED);
    }
}
