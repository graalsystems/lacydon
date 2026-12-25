package graal.systems.system.iceberg;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The {@link PolarisReconciler} pass sets the bucket policy again BEFORE reconciling: in
 * {@code rest} mode, the facade hardly signs anything anymore and so no longer set it (observed on dev on
 * 2026-10-26: image 16d79c16 deployed, no "bucket policy … set" line).
 */
class PolarisReconcilerTest {

    private static PolarisCatalog catalog() {
        PolarisSettings settings = new PolarisSettings(PolarisSettings.Mode.REST, "", "graal", "POLARIS", false, Duration.ofMinutes(5),
                new PolarisSettings.Storage("graal-iceberg", "", "", "", "us-east-1", "", "", "", ""), false, false);
        // Without a client or issuer: reconcile() returns an empty report, without network.
        return new PolarisCatalog(settings, null, null, null, null, null);
    }

    @Test
    @DisplayName("the bucket policy is reapplied before each pass")
    void bucketPolicyBeforeEachPass() {
        List<String> calls = new ArrayList<>();
        PolarisReconciler reconciler = new PolarisReconciler(catalog(), null, () -> calls.add("policy"));

        PolarisCatalog.Report first = reconciler.once().block();
        PolarisCatalog.Report second = reconciler.once().block();

        assertThat(first).isNotNull();
        assertThat(second).isNotNull();
        assertThat(calls).containsExactly("policy", "policy");
    }

    @Test
    @DisplayName("a failure to apply it (RGW unreachable) does not cut the pass")
    void bucketPolicyFailureDoesNotStopThePass() {
        PolarisReconciler reconciler = new PolarisReconciler(catalog(), null, () -> {
            throw new IllegalStateException("RGW unreachable");
        });

        assertThat(reconciler.once().block()).isNotNull();
    }

    @Test
    @DisplayName("a failure that repeats at every pass is warned once, not every five minutes")
    void aRepeatedFailureIsWarnedOnce() {
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> logs = new ch.qos.logback.core.read.ListAppender<>();
        ch.qos.logback.classic.Logger logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(PolarisReconciler.class);
        logs.start();
        logger.addAppender(logs);
        try {
            PolarisReconciler reconciler = new PolarisReconciler(catalog(), null, () -> {
                throw new IllegalStateException("refused");
            });
            reconciler.once().block();
            reconciler.once().block();

            assertThat(logs.list).filteredOn(e -> e.getLevel() == ch.qos.logback.classic.Level.WARN).hasSize(1);
        } finally {
            logger.detachAppender(logs);
        }
    }


    @Test
    @DisplayName("a policy that nothing can set is said at start-up, once, with the setting's name")
    void absenceSaidAtStartUp() throws Exception {
        PolarisSettings settings = new PolarisSettings(PolarisSettings.Mode.REST, "http://polaris:8181", "graal", "POLARIS", false,
                Duration.ZERO, new PolarisSettings.Storage("graal-iceberg", "", "http://rgw", "", "us-east-1", "arn:x", "", "", ""),
                false, false);
        IcebergOidcIssuer issuer = IcebergOidcIssuer.of("http://graal-api-svc.graal.svc/iceberg/oidc",
                IcebergOidcIssuerTest.vaultValue(IcebergOidcIssuerTest.p256()), Duration.ofMinutes(10)).orElseThrow();
        PolarisCatalog polaris = new PolarisCatalog(settings, issuer, new PolarisClient(settings, issuer), null, null, null);
        IcebergCatalogs catalogs = new IcebergCatalogs(new IcebergSettings("", "", "", "graal", "s3://graal-iceberg/", "", "",
                "us-east-1", "", "", ""));
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> logs = new ch.qos.logback.core.read.ListAppender<>();
        ch.qos.logback.classic.Logger logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(PolarisReconciler.class);
        logs.start();
        logger.addAppender(logs);
        try {
            PolarisReconciler reconciler = new PolarisReconciler(polaris, null, LakeBucketPolicy.of(catalogs, settings, null));
            reconciler.start();
            reconciler.once();
            reconciler.ensureBucketPolicy();

            assertThat(logs.list).filteredOn(e -> e.getLevel() == ch.qos.logback.classic.Level.WARN).singleElement()
                    .satisfies(e -> assertThat(e.getFormattedMessage()).contains("bucket", "GRAAL_ICEBERG_S3_ACCESS_KEY"));
        } finally {
            logger.detachAppender(logs);
        }
    }

}
