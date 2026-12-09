// SPDX-License-Identifier: Apache-2.0
package graal.systems.k8s;

import io.fabric8.kubernetes.api.model.ConfigMapBuilder;
import io.fabric8.kubernetes.api.model.ConfigMapListBuilder;
import io.fabric8.kubernetes.api.model.StatusBuilder;
import io.fabric8.kubernetes.api.model.batch.v1.JobBuilder;
import io.fabric8.kubernetes.api.model.batch.v1.JobListBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.server.mock.KubernetesMockServer;
import io.fabric8.mockwebserver.http.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Le Role {@code graal-scheduler} n'accorde pas {@code deletecollection} : un ménage par labels
 * doit LISTER puis supprimer PAR NOM. L'apiserver simulé n'a aucune réponse pour un DELETE de
 * collection — l'ancien {@code withLabels(..).delete()} n'y supprimait rien.
 */
class KubernetesUtilsDeleteEachTest {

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
    @DisplayName("les ConfigMaps d'un run : listées par labels, supprimées une par une par leur nom, jamais en collection")
    void configMapsAreDeletedByName() throws Exception {
        String base = "/api/v1/namespaces/" + NS + "/configmaps";
        this.server.expect().get().withPath(base + "?labelSelector=job_id%3Dj1%2Crun_id%3Dr1")
                .andReturn(200, new ConfigMapListBuilder().addToItems(
                        new ConfigMapBuilder().withNewMetadata().withName("k-run-configmap").endMetadata().build(),
                        new ConfigMapBuilder().withNewMetadata().withName("k-liquibase-configmap").endMetadata().build()).build())
                .once();
        this.server.expect().delete().withPath(base + "/k-run-configmap").andReturn(200, new StatusBuilder().withStatus("Success").build()).once();
        this.server.expect().delete().withPath(base + "/k-liquibase-configmap").andReturn(200, new StatusBuilder().withStatus("Success").build()).once();

        int deleted = KubernetesUtils.deleteEach(this.client.configMaps().inNamespace(NS), new java.util.TreeMap<>(Map.of("job_id", "j1", "run_id", "r1")));

        assertThat(deleted).isEqualTo(2);
        List<String> deletes = deletes();
        assertThat(deletes).containsExactlyInAnyOrder(base + "/k-run-configmap", base + "/k-liquibase-configmap");
        assertThat(deletes).noneMatch(p -> p.contains("labelSelector"));
    }

    @Test
    @DisplayName("le Job d'un run tué : supprimé par son nom (avant : DELETE de collection refusé, run « killed » mais pods vivants)")
    void jobIsDeletedByName() throws Exception {
        String base = "/apis/batch/v1/namespaces/" + NS + "/jobs";
        this.server.expect().get().withPath(base + "?labelSelector=run_id%3Dr1")
                .andReturn(200, new JobListBuilder().addToItems(new JobBuilder().withNewMetadata().withName("k-job").endMetadata().build()).build())
                .once();
        this.server.expect().delete().withPath(base + "/k-job").andReturn(200, new StatusBuilder().withStatus("Success").build()).once();

        assertThat(KubernetesUtils.deleteEach(this.client.batch().v1().jobs().inNamespace(NS), Map.of("run_id", "r1"))).isEqualTo(1);
        assertThat(deletes()).containsExactly(base + "/k-job");
    }

    @Test
    @DisplayName("le ménage d'un run tué, avec un client SANS contexte courant (in-cluster, comme sur dev) : Job et ConfigMap supprimés par nom")
    void cleanupWorksWithoutCurrentContext() throws Exception {
        // Avant : chaque étape journalisait getConfiguration().getCurrentContext().getName() — null
        // en mode in-cluster — d'où une NPE avant le DELETE, rattrapée en silence : rien supprimé,
        // rien journalisé (mesuré sur dev le 2026-10-02 : Job et pod toujours Running après le kill).
        io.fabric8.kubernetes.client.Config inCluster = new io.fabric8.kubernetes.client.ConfigBuilder(io.fabric8.kubernetes.client.Config.empty())
                .withMasterUrl(this.client.getMasterUrl().toString()).withTrustCerts(true).withNamespace(NS).build();
        KubernetesClient withoutContext = new io.fabric8.kubernetes.client.KubernetesClientBuilder().withConfig(inCluster).build();
        assertThat(withoutContext.getConfiguration().getCurrentContext()).as("pas de contexte courant, comme in-cluster").isNull();
        Map<String, String> labels = new java.util.TreeMap<>(Map.of("job_id", "j1", "run_id", "r1"));
        String jobs = "/apis/batch/v1/namespaces/" + NS + "/jobs";
        String configMaps = "/api/v1/namespaces/" + NS + "/configmaps";
        this.server.expect().get().withPath(jobs + "?labelSelector=job_id%3Dj1%2Crun_id%3Dr1")
                .andReturn(200, new JobListBuilder().addToItems(new JobBuilder().withNewMetadata().withName("k-job").endMetadata().build()).build()).once();
        this.server.expect().delete().withPath(jobs + "/k-job").andReturn(200, new StatusBuilder().withStatus("Success").build()).once();
        this.server.expect().get().withPath(configMaps + "?labelSelector=job_id%3Dj1%2Crun_id%3Dr1")
                .andReturn(200, new ConfigMapListBuilder().addToItems(new ConfigMapBuilder().withNewMetadata().withName("k-run-configmap").endMetadata().build()).build()).once();
        this.server.expect().delete().withPath(configMaps + "/k-run-configmap").andReturn(200, new StatusBuilder().withStatus("Success").build()).once();

        new KubernetesUtils().deleteResourcesWithLabels(withoutContext, NS, labels).block();
        withoutContext.close();

        assertThat(deletes()).contains(jobs + "/k-job", configMaps + "/k-run-configmap").noneMatch(p -> p.contains("labelSelector"));
    }

    private List<String> deletes() throws InterruptedException {
        List<String> paths = new ArrayList<>();
        RecordedRequest request;
        while ((request = this.server.takeRequest(100, TimeUnit.MILLISECONDS)) != null) {
            if ("DELETE".equals(request.getMethod())) {
                paths.add(request.getPath());
            }
        }
        return paths;
    }
}
