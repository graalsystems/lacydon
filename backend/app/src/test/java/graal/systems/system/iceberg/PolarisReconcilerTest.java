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
 * La passe de {@link PolarisReconciler} repose la politique du bucket AVANT de réconcilier : en mode
 * {@code rest}, la façade ne signe presque plus rien et ne la reposait donc plus (constaté sur dev le
 * 2026-10-26 : image 16d79c16 déployée, aucune ligne « politique du bucket … posée »).
 */
class PolarisReconcilerTest {

    private static PolarisCatalog catalog() {
        PolarisSettings settings = new PolarisSettings(PolarisSettings.Mode.REST, "", "graal", "POLARIS", false, Duration.ofMinutes(5),
                new PolarisSettings.Storage("graal-iceberg", "", "", "", "us-east-1", "", "", "", ""), false, false);
        // Sans client ni émetteur : reconcile() rend un rapport vide, sans réseau.
        return new PolarisCatalog(settings, null, null, null, null, null);
    }

    @Test
    @DisplayName("la politique du bucket est reposée avant chaque passe")
    void bucketPolicyBeforeEachPass() {
        List<String> calls = new ArrayList<>();
        PolarisReconciler reconciler = new PolarisReconciler(catalog(), null, () -> calls.add("politique"));

        PolarisCatalog.Report first = reconciler.once().block();
        PolarisCatalog.Report second = reconciler.once().block();

        assertThat(first).isNotNull();
        assertThat(second).isNotNull();
        assertThat(calls).containsExactly("politique", "politique");
    }

    @Test
    @DisplayName("un échec de la pose (RGW injoignable) ne coupe pas la passe")
    void bucketPolicyFailureDoesNotStopThePass() {
        PolarisReconciler reconciler = new PolarisReconciler(catalog(), null, () -> {
            throw new IllegalStateException("RGW injoignable");
        });

        assertThat(reconciler.once().block()).isNotNull();
    }
}
