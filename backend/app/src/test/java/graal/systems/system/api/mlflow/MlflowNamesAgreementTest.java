package graal.systems.system.api.mlflow;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.system.Project;
import graal.systems.system.mlflow.MlflowNames;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Le proxy ({@code system.api.mlflow}) et le magasin ({@code system.mlflow}, ADR 0042) nomment et
 * marquent les objets MLflow de la MÊME façon : sinon ce que le client {@code mlflow} écrit par le proxy
 * disparaîtrait de {@code /api/v1}. Les deux adaptateurs ne dépendent pas l'un de l'autre (règle 3 de
 * {@code HexagonalArchitectureTest}) : ce test les compare.
 */
class MlflowNamesAgreementTest {

    @Test
    @DisplayName("mêmes tags d'appartenance, même préfixe d'expérience et de modèle enregistré")
    void proxyAndStoreAgree() {
        assertThat(MlflowNames.TAG_TENANT).isEqualTo(MlflowProxyHandler.TAG_TENANT);
        assertThat(MlflowNames.TAG_PROJECT).isEqualTo(MlflowProxyHandler.TAG_PROJECT);
        assertThat(MlflowNames.RESERVED_TAG_PREFIX).isEqualTo(MlflowProxyHandler.RESERVED_TAG_PREFIX);
        Tenant tenant = new Tenant();
        tenant.setId("energie-demo");
        Project project = new Project();
        project.setId("4f1c");
        MlflowProxyHandler.Target target = new MlflowProxyHandler.Target(tenant, project);
        assertThat(MlflowNames.registryPrefix("energie-demo", "4f1c")).isEqualTo(MlflowProxyHandler.registryPrefix(target));
        assertThat(MlflowNames.experimentPrefix("energie-demo", "4f1c")).isEqualTo(target.prefix());
    }
}
