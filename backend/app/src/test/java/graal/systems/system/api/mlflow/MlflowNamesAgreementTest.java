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
 * The proxy ({@code system.api.mlflow}) and the store ({@code system.mlflow}, ADR 0042) name and
 * mark MLflow objects the SAME way: otherwise what the {@code mlflow} client writes through the proxy
 * would disappear from {@code /api/v1}. The two adapters do not depend on each other (rule 3 of
 * {@code HexagonalArchitectureTest}): this test compares them.
 */
class MlflowNamesAgreementTest {

    @Test
    @DisplayName("same membership tags, same experiment and registered model prefix")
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
