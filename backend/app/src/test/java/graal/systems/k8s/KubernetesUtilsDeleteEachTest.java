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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The {@code graal-scheduler} Role does not grant {@code deletecollection}: a cleanup by labels
 * must LIST then delete BY NAME. The simulated apiserver has no answer for a collection
 * DELETE — the old {@code withLabels(..).delete()} deleted nothing there.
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
    @DisplayName("a run's ConfigMaps: listed by labels, deleted one by one by name, never as a collection")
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
    @DisplayName("the Job of a killed run: deleted by its name (before: collection DELETE refused, run “killed” but pods alive)")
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
    @DisplayName("cleanup of a killed run, with a client WITHOUT a current context (in-cluster, as on dev): Job and ConfigMap deleted by name")
    void cleanupWorksWithoutCurrentContext() throws Exception {
        // Before: each step logged getConfiguration().getCurrentContext().getName() — null
        // in in-cluster mode — hence an NPE before the DELETE, silently caught: nothing deleted,
        // nothing logged (measured on dev on 2026-10-02: Job and pod still Running after the kill).
        io.fabric8.kubernetes.client.Config inCluster = new io.fabric8.kubernetes.client.ConfigBuilder(io.fabric8.kubernetes.client.Config.empty())
                .withMasterUrl(this.client.getMasterUrl().toString()).withTrustCerts(true).withNamespace(NS).build();
        KubernetesClient withoutContext = new io.fabric8.kubernetes.client.KubernetesClientBuilder().withConfig(inCluster).build();
        assertThat(withoutContext.getConfiguration().getCurrentContext()).as("no current context, as in-cluster").isNull();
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

    @Test
    @DisplayName("the program of a run: a refusal comes back with its cause; the Deployments are only asked for where one holds the program")
    void theProgramOfARunIsDeletedOrTheCallerKnows() throws Exception {
        Map<String, String> labels = Map.of("run_id", "r1");
        String jobs = "/apis/batch/v1/namespaces/" + NS + "/jobs";
        String deployments = "/apis/apps/v1/namespaces/" + NS + "/deployments";
        this.server.expect().get().withPath(jobs + "?labelSelector=run_id%3Dr1")
                .andReturn(200, new JobListBuilder().addToItems(new JobBuilder().withNewMetadata().withName("k-job").endMetadata().build()).build()).times(2);
        this.server.expect().get().withPath(jobs + "?labelSelector=run_id%3Dr1").andReturn(200, new JobListBuilder().build()).always();
        this.server.expect().delete().withPath(jobs + "/k-job").andReturn(403, refusal()).once();
        this.server.expect().delete().withPath(jobs + "/k-job").andReturn(200, new StatusBuilder().withStatus("Success").build()).once();
        this.server.expect().get().withPath(deployments + "?labelSelector=run_id%3Dr1").andReturn(403, refusal()).always();
        KubernetesUtils utils = new KubernetesUtils();

        assertThatThrownBy(() -> utils.deleteProgramWithLabels(this.client, NS, labels, false).block()).satisfies(KubernetesUtilsDeleteEachTest::isRefused);
        utils.deleteProgramWithLabels(this.client, NS, labels, false).block();
        assertThat(deletes()).as("asked again, the Job went; no Deployment looked for").containsExactly(jobs + "/k-job", jobs + "/k-job");
        assertThatThrownBy(() -> utils.deleteProgramWithLabels(this.client, NS, labels, true).block()).as("a continuous job")
                .satisfies(KubernetesUtilsDeleteEachTest::isRefused);
    }

    private static io.fabric8.kubernetes.api.model.Status refusal() {
        return new StatusBuilder().withStatus("Failure").withCode(403).withMessage("forbidden").build();
    }

    private static void isRefused(Throwable error) {
        assertThat(error).isInstanceOfSatisfying(io.fabric8.kubernetes.client.KubernetesClientException.class, e -> assertThat(e.getCode()).isEqualTo(403));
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
