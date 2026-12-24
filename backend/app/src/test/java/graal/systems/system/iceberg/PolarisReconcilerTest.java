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
}
