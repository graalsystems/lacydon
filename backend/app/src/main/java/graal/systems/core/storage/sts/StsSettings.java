package graal.systems.core.storage.sts;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.time.Duration;

/**
 * The settings of the temporary credentials of runs ({@code graal.storage.sts.*}, [ADR 0101]). The load
 * bounds are HARD ceilings: nothing exceeds them, one request too many fails explicitly.
 *
 * @param enabled           {@code graal.storage.sts.enabled} — false by default: runs receive the permanent
 *                          keys as before
 * @param allowUntrusted    {@code graal.storage.sts.allow-untrusted} — does an UNtrusted infrastructure receive
 *                          bounded temporary credentials (libraries, hadoop staging)? False by default
 * @param endpoint          the endpoint of the STS, which is that of the storage of the covered buckets
 * @param region            the signing region
 * @param roleArn           the single role of the platform (RGW); MinIO ignores it
 * @param accessKey         the caller's access key (user {@code graal-sts}, whom the role trusts)
 * @param secretKey         its secret
 * @param maxConcurrent     simultaneous STS calls at most (all requests together)
 * @param ratePerSecond     STS calls per second at most
 * @param acquireTimeout    maximum wait for a slot; beyond it, {@code THROTTLED} without a call
 * @param maxDuration       maximum requested duration (≤ {@code max_session_duration} of the role)
 * @param reuseMargin       validity margin required on top of the run duration to reuse a cache entry
 * @param retries           retries on a transient outage (never on a refusal)
 * @param backoff           wait before the first retry (then doubled, with jitter)
 * @param circuitFailures   consecutive transient failures that open the circuit breaker
 * @param circuitOpen       how long the circuit breaker stays open
 * @param cacheMaxEntries   cache entries at most
 */
public record StsSettings(boolean enabled, boolean allowUntrusted, String endpoint, String region, String roleArn,
                          String accessKey, String secretKey, int maxConcurrent, double ratePerSecond,
                          Duration acquireTimeout, Duration maxDuration, Duration reuseMargin, int retries,
                          Duration backoff, int circuitFailures, Duration circuitOpen, int cacheMaxEntries) {

    /** The minimum of AWS and RGW ({@code rgw_sts_min_session_duration}, 900 s by default). */
    public static final Duration MIN_DURATION = Duration.ofSeconds(900);

    public static StsSettings disabled() {
        return new StsSettings(false, false, null, "us-east-1", null, null, null, 4, 10, Duration.ofSeconds(5),
                Duration.ofHours(1), Duration.ofMinutes(5), 2, Duration.ofMillis(200), 5, Duration.ofSeconds(30), 1000);
    }

    public StsSettings {
        if (maxConcurrent < 1 || ratePerSecond <= 0 || retries < 0 || circuitFailures < 1 || cacheMaxEntries < 1) {
            throw new IllegalArgumentException("graal.storage.sts: invalid limits (max-concurrent ≥ 1, rate-per-second > 0, "
                    + "retries ≥ 0, circuit-failures ≥ 1, cache-max-entries ≥ 1)");
        }
        if (maxDuration == null || maxDuration.compareTo(MIN_DURATION) < 0) {
            throw new IllegalArgumentException("graal.storage.sts.max-duration must be at least 900 s (PT15M)");
        }
    }
}
