// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.scheduler.k8s;

import io.fabric8.kubernetes.api.model.apps.DeploymentBuilder;
import io.fabric8.kubernetes.api.model.apps.DeploymentListBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.server.mock.KubernetesMockServer;
import io.fabric8.mockwebserver.http.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 2026-12-06 sur dev : un démarrage d'espace rendait 500 sur un 409 Conflict du PATCH du Deployment
 * ({@code edit()} envoyait la {@code resourceVersion} lue). Le démarrage et l'arrêt posent désormais
 * {@code spec.replicas} par un merge patch qui ne porte que ce champ.
 */
class WorkspaceReplicasPatchTest {

    private static final String NS = "graal-run";
    private final KubernetesMockServer server = new KubernetesMockServer(false);
    private KubernetesClient client;

    @BeforeEach
    void start() {
        this.server.init();
        this.client = this.server.createClient();
    }

    @AfterEach
    void stop() {
        this.client.close();
        this.server.destroy();
    }

    @Test
    @DisplayName("démarrer : merge patch de spec.replicas seul, sans resourceVersion — rien qui puisse rendre 409")
    void startPatchesOnlyTheReplicas() throws Exception {
        String base = "/apis/apps/v1/namespaces/" + NS + "/deployments";
        this.server.expect().get().withPath(base + "?labelSelector=tenant_id%3Dt1%2Cworkspace_id%3Dw1")
                .andReturn(200, new DeploymentListBuilder().addToItems(new DeploymentBuilder().withNewMetadata()
                        .withName("ws-abc").withResourceVersion("42").endMetadata().withNewSpec().withReplicas(0).endSpec().build()).build())
                .once();
        // fabric8 relit l'objet avant un patch par nom ; la version lue n'entre pas dans le corps envoyé.
        this.server.expect().get().withPath(base + "/ws-abc")
                .andReturn(200, new DeploymentBuilder().withNewMetadata().withName("ws-abc").withResourceVersion("43").endMetadata()
                        .withNewSpec().withReplicas(0).endSpec().build())
                .always();
        this.server.expect().patch().withPath(base + "/ws-abc")
                .andReturn(200, new DeploymentBuilder().withNewMetadata().withName("ws-abc").endMetadata()
                        .withNewSpec().withReplicas(1).endSpec().build())
                .once();

        int patched = KubernetesWorkspaceSchedulerAdapter.setReplicas(this.client, NS,
                new TreeMap<>(Map.of("tenant_id", "t1", "workspace_id", "w1")), 1);

        assertThat(patched).isEqualTo(1);
        RecordedRequest patch = null;
        for (int i = 0; i < this.server.getRequestCount(); i++) {
            RecordedRequest r = this.server.takeRequest(5, TimeUnit.SECONDS);
            if ("PATCH".equals(r.getMethod())) {
                patch = r;
            }
        }
        assertThat(patch).isNotNull();
        assertThat(patch.getHeader("Content-Type")).startsWith("application/merge-patch+json");
        assertThat(patch.getBody().readUtf8()).isEqualTo("{\"spec\":{\"replicas\":1}}");
    }
}
