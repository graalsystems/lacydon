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
 * Dette 53 (soldée le 2026-10-03) : le proxy du metastore Hive ({@code docker.io/graalsystems/meta-proxy},
 * {@code metastore.proxy.container.yaml.ftl}) ne part plus dans {@code graal-run}. Les deux seuls
 * chemins qui le déployaient — un entrepôt Starburst géré et un flux Pulsar géré (copie du
 * déploiement Starburst) — répondaient 501 {@code feature_disabled} au domaine ET à l'adaptateur. Le flux
 * Pulsar géré est servi depuis le 2026-10-19 SANS ce proxy ({@code runtime-images/pulsar} en standalone,
 * {@code StreamTemplateComplianceTest}) ; l'entrepôt Starburst reste en 501.
 * Les adaptateurs sont des mocks à méthodes réelles, sans aucun champ : si la garde laissait passer,
 * l'appel tomberait en NPE au lieu du 501.
 */
class MetastoreProxyCutTest {

    private static void assertDisabled(Throwable e, String feature) {
        assertThat(e).isInstanceOfSatisfying(FeatureDisabledException.class,
                f -> assertThat(f.getFeature()).isEqualTo(feature));
    }

    @Test
    @DisplayName("Adaptateur : déployer un entrepôt Starburst répond 501 datawarehouse.starburst")
    void starburstDeploymentIs501() {
        KubernetesDataWarehouseSchedulerAdapter adapter = Mockito.mock(KubernetesDataWarehouseSchedulerAdapter.class,
                Mockito.CALLS_REAL_METHODS);
        DataWarehouse dataWarehouse = new DataWarehouse();
        dataWarehouse.setOptions(new StarburstOptions());
        StepVerifier.create(adapter.create(new Tenant(), dataWarehouse, null, List.of()))
                .verifyErrorSatisfies(e -> assertDisabled(e, "datawarehouse.starburst"));
    }
}
