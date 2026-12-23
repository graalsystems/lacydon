package graal.systems.app.storage;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.metrics.GraalMeter;
import graal.systems.core.storage.sts.AwsSdkStsCaller;
import graal.systems.core.storage.sts.RunStorageCredentials;
import graal.systems.core.storage.sts.StsSettings;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;
import java.time.Duration;

/**
 * The temporary credentials of runs ([ADR 0101]): {@code graal.storage.sts.*}. Off by default — the bean always
 * exists (the scheduler and the domain consult it) and says {@code enabled() == false}. Armed without an
 * endpoint, role or caller keys: graal-api refuses to start, naming the variable, rather than a run that fails
 * later.
 */
@Slf4j
@Configuration(proxyBeanMethods = false)
public class RunStorageCredentialsConfiguration {

    @Bean
    public RunStorageCredentials runStorageCredentials(
            @Value("${graal.storage.sts.enabled:false}") boolean enabled,
            @Value("${graal.storage.sts.allow-untrusted:false}") boolean allowUntrusted,
            @Value("${graal.storage.sts.endpoint:}") String endpoint,
            @Value("${graal.storage.sts.region:us-east-1}") String region,
            @Value("${graal.storage.sts.role-arn:}") String roleArn,
            @Value("${graal.storage.sts.access-key:}") String accessKey,
            @Value("${graal.storage.sts.secret-key:}") String secretKey,
            @Value("${graal.storage.sts.max-concurrent:4}") int maxConcurrent,
            @Value("${graal.storage.sts.rate-per-second:10}") double ratePerSecond,
            @Value("${graal.storage.sts.acquire-timeout:PT5S}") Duration acquireTimeout,
            @Value("${graal.storage.sts.max-duration:PT1H}") Duration maxDuration,
            @Value("${graal.storage.sts.reuse-margin:PT5M}") Duration reuseMargin,
            @Value("${graal.storage.sts.retries:2}") int retries,
            @Value("${graal.storage.sts.backoff:PT0.2S}") Duration backoff,
            @Value("${graal.storage.sts.circuit-failures:5}") int circuitFailures,
            @Value("${graal.storage.sts.circuit-open:PT30S}") Duration circuitOpen,
            @Value("${graal.storage.sts.cache-max-entries:1000}") int cacheMaxEntries,
            ObjectProvider<MeterRegistry> meterRegistry) {
        if (!enabled) {
            return RunStorageCredentials.disabled();
        }
        require(endpoint, "GRAAL_STORAGE_STS_ENDPOINT");
        require(accessKey, "GRAAL_STORAGE_STS_ACCESS_KEY");
        require(secretKey, "GRAAL_STORAGE_STS_SECRET_KEY");
        StsSettings settings = new StsSettings(true, allowUntrusted, endpoint.trim(), region, roleArn, accessKey, secretKey,
                maxConcurrent, ratePerSecond, acquireTimeout, maxDuration, reuseMargin, retries, backoff, circuitFailures,
                circuitOpen, cacheMaxEntries);
        log.info("Temporary run credentials (ADR 0101): ARMED on {} (role {}), {} concurrent call(s), {}/s, "
                        + "lifetime ≤ {}, untrusted infrastructures {}", settings.endpoint(),
                roleArn == null || roleArn.isBlank() ? "none (MinIO: caller's permissions ∩ session)" : roleArn, maxConcurrent, ratePerSecond, maxDuration,
                allowUntrusted ? "ALLOWED" : "refused");
        return new RunStorageCredentials(settings, new AwsSdkStsCaller(settings), meterRegistry.getIfAvailable(GraalMeter::noop),
                Clock.systemUTC());
    }

    private static void require(String value, String variable) {
        if (value == null || value.isBlank() || "<no value>".equals(value.trim())) {
            throw new IllegalStateException(variable + " is empty although graal.storage.sts.enabled is true (ADR 0101, backend/ENV.md)");
        }
    }
}
