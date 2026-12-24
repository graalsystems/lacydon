package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 LAYER4
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.FeatureDisabledException;
import graal.systems.core.Tenant;
import graal.systems.system.DataWarehouse;
import graal.systems.system.StarburstOptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import reactor.test.StepVerifier;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Debt 53 (settled on 2026-10-03): the Hive metastore proxy ({@code docker.io/graalsystems/meta-proxy},
 * {@code metastore.proxy.container.yaml.ftl}) no longer goes into {@code graal-run}. The only two
 * paths that deployed it — a managed Starburst warehouse and a managed Pulsar stream (copy of the
 * Starburst deployment) — answered 501 {@code feature_disabled} at the domain AND at the adapter. The managed
 * Pulsar stream has been served since 2026-10-19 WITHOUT this proxy ({@code runtime-images/pulsar} standalone,
 * {@code StreamTemplateComplianceTest}); the Starburst warehouse stays at 501.
 * The adapters are mocks with real methods, without any field: if the guard let through,
 * the call would fail with an NPE instead of the 501.
 */
class MetastoreProxyCutTest {

    private static void assertDisabled(Throwable e, String feature) {
        assertThat(e).isInstanceOfSatisfying(FeatureDisabledException.class,
                f -> assertThat(f.getFeature()).isEqualTo(feature));
    }

    @Test
    @DisplayName("Adapter: deploying a Starburst warehouse returns 501 datawarehouse.starburst")
    void starburstDeploymentIs501() {
        KubernetesDataWarehouseSchedulerAdapter adapter = Mockito.mock(KubernetesDataWarehouseSchedulerAdapter.class,
                Mockito.CALLS_REAL_METHODS);
        DataWarehouse dataWarehouse = new DataWarehouse();
        dataWarehouse.setOptions(new StarburstOptions());
        StepVerifier.create(adapter.create(new Tenant(), dataWarehouse, null, List.of()))
                .verifyErrorSatisfies(e -> assertDisabled(e, "datawarehouse.starburst"));
    }
}
