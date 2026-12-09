package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.DataWarehouse;
import graal.systems.system.StarburstOptions;
import graal.systems.k8s.KubernetesUtils;
import graal.systems.k8s.NamespaceUtils;
import graal.systems.common.FreemarkerRenderer;
import graal.systems.core.Tenant;
import io.fabric8.kubernetes.client.NamespacedKubernetesClient;
import io.fabric8.kubernetes.client.server.mock.KubernetesMockServer;
import org.apache.commons.io.IOUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mockito;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.junit.jupiter.SpringExtension;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

@ExtendWith({SpringExtension.class})
@ContextConfiguration()
public class KubernetesDataWarehouseSchedulerAdapterTests {

    private final FreemarkerRenderer freemarkerRenderer = new FreemarkerRenderer(Optional.empty());

    // fabric8 7 a supprime KubernetesServer, qui etait une @Rule JUnit 4 ; le remplacant publie
    // en 8.0.0 est KubernetesMockServer, dont le cycle de vie se pilote a la main
    // (init() / destroy()) et qui fabrique les clients avec createClient() et non getClient().
    public final KubernetesMockServer server = new KubernetesMockServer(false);

    @BeforeEach
    public void startMockServer() {
        this.server.init();
    }

    @AfterEach
    public void stopMockServer() {
        this.server.destroy();
    }

    @MockitoBean
    private KubernetesUtils kubernetesUtils;

    @MockitoBean
    private NamespaceUtils namespaceUtils;

    private Tenant tenant;

    public NamespacedKubernetesClient createMockClient() {
        return this.server.createClient();
    }

    @BeforeEach
    public void before() {
        Mockito.reset(this.kubernetesUtils, this.namespaceUtils);

        this.tenant = new Tenant();
        this.tenant.setRealm("realm-test");
        this.tenant.setId("tenant-id");

    }

    @Test
    public void renderLicence() throws Exception {

        // Given
        DataWarehouse dataWarehouse = new DataWarehouse();
        dataWarehouse.setId("dataWarehouse-id");
        StarburstOptions options = new StarburstOptions();
        options.setLicence("""
                {"key": "value"}
                """);
        dataWarehouse.setOptions(options);

        Map<String, Object> root = new HashMap<>();
        root.put("tenant", this.tenant);
        root.put("namespace", "test");
        root.put("key", "key");
        root.put("datawarehouse", dataWarehouse);
        //
        Map<String, String> kc = new HashMap<>();
        kc.put("masterUrl", "kubernetes.default.svc.cluster.local");
        root.put("kubeConfig", kc);

        // When
        String runSh = IOUtils.toString(this.freemarkerRenderer.renderFromTemplate("starburst.licence.json.ftl", root), StandardCharsets.UTF_8);

        // Then
        assertThat(runSh).isEqualTo("""
                ---
                apiVersion: v1
                kind: ConfigMap
                metadata:
                  name: key-license
                  namespace: test
                  labels:
                    tenant_id: tenant-id
                    datawarehouse_id: dataWarehouse-id
                data:
                  starburstdata.license: |-
                    {"key": "value"}

                """);
    }
}
