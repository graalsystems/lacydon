package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.common.FreemarkerRenderer;
import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
import io.fabric8.kubernetes.api.model.Service;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.apps.DeploymentBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.server.mock.KubernetesMockServer;
import io.fabric8.kubernetes.client.utils.Serialization;
import io.fabric8.mockwebserver.http.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The Service of a CONTINUOUS docker job is owned by its Deployment (the garbage collector removes it with it); a
 * refused Service removes the Deployment. 2026-11-26 (Vincent's decision B, ADR 0018): NO Ingress — neither
 * created, nor looked up, nor deleted: the {@code graal-scheduler} Role does not grant them, and cert-manager
 * would have set a TLS Secret in {@code graal-run}. The service remains reachable in the cluster through
 * {@code continuous-job-<job id>:8080}.
 *
 * <p>The simulated apiserver only accepts the expected calls: any other gets a 404 and fails the call.</p>
 */
class ContinuousJobDeploymentTest {

    private static final String NAMESPACE = "graal-run";
    private static final String SERVICES = "/api/v1/namespaces/" + NAMESPACE + "/services";
    private static final String DEPLOYMENT = "/apis/apps/v1/namespaces/" + NAMESPACE + "/deployments/runkey-continuous-job";

    private final KubernetesMockServer server = new KubernetesMockServer(false);
    private final FreemarkerRenderer renderer = new FreemarkerRenderer(Optional.empty());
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

    private static Map<String, Object> continuousRoot() {
        return TemplateModels.prepared(TemplateModels.continuous(TemplateModels.options("docker")));
    }

    private static Deployment owner() {
        return new DeploymentBuilder().withApiVersion("apps/v1").withKind("Deployment")
                .withMetadata(new ObjectMetaBuilder().withName("runkey-continuous-job").withUid("deployment-uid").build())
                .build();
    }

    private List<RecordedRequest> requests() throws InterruptedException {
        List<RecordedRequest> calls = new ArrayList<>();
        for (int i = 0; i < this.server.getRequestCount(); i++) {
            calls.add(this.server.takeRequest());
        }
        return calls;
    }

    @Test
    @DisplayName("the Service only, owned by the Deployment; no call to Ingresses (decision B, 2026-11-26)")
    void onlyTheServiceIsCreatedAndOwnedByTheDeployment() throws Exception {
        this.server.expect().post().withPath(SERVICES).andReturn(201, new Service()).once();

        KubernetesJobSchedulerAdapter.deployContinuousCompanions(this.client, this.renderer, continuousRoot(), NAMESPACE, owner());

        List<RecordedRequest> calls = requests();
        assertThat(calls).extracting(r -> r.getMethod() + " " + r.getPath()).containsExactly("POST " + SERVICES);
        assertThat(calls).extracting(RecordedRequest::getPath).noneMatch(path -> path.contains("ingresses"));
        Service service = Serialization.unmarshal(calls.get(0).getUtf8Body(), Service.class);
        assertThat(service.getMetadata().getOwnerReferences()).singleElement().satisfies(ref -> {
            assertThat(ref.getKind()).isEqualTo("Deployment");
            assertThat(ref.getApiVersion()).isEqualTo("apps/v1");
            assertThat(ref.getName()).isEqualTo("runkey-continuous-job");
            assertThat(ref.getUid()).isEqualTo("deployment-uid");
        });
        assertThat(service.getMetadata().getLabels()).containsEntry("tenant_id", "energie-demo").containsEntry("run_id", "run-id");
        // The documented entry point (backend/CLAUDE.md, ADR 0018): continuous-job-<job id>, port 8080.
        assertThat(service.getMetadata().getName()).isEqualTo("continuous-job-job-id");
        assertThat(service.getSpec().getPorts()).singleElement().satisfies(port -> assertThat(port.getPort()).isEqualTo(8080));
        assertThat(service.getSpec().getSelector()).containsEntry("app", "runkey-continuous-job");
    }

    @Test
    @DisplayName("Service refused: the Deployment is deleted by its name and the error propagates (no half-deployed service)")
    void aRefusedServiceDeletesTheDeployment() throws Exception {
        this.server.expect().post().withPath(SERVICES).andReturn(409, "{\"kind\":\"Status\",\"code\":409,\"reason\":\"AlreadyExists\"}").once();
        this.server.expect().delete().withPath(DEPLOYMENT).andReturn(200, "{}").once();

        assertThatThrownBy(() -> KubernetesJobSchedulerAdapter.deployContinuousCompanions(this.client, this.renderer, continuousRoot(), NAMESPACE, owner()))
                .isInstanceOf(RuntimeException.class);
        assertThat(requests()).extracting(r -> r.getMethod() + " " + r.getPath()).containsExactly("POST " + SERVICES, "DELETE " + DEPLOYMENT);
    }
}
