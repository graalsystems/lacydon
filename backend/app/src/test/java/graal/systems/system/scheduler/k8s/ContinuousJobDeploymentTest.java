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
 * Le Service d'un job docker CONTINU est possédé par son Deployment (le ramasse-miettes le retire avec lui) ; un
 * Service refusé retire le Deployment. 2026-11-26 (décision B de Vincent, ADR 0018) : AUCUN Ingress — ni créé, ni
 * cherché, ni supprimé : le Role {@code graal-scheduler} ne les accorde pas, et cert-manager aurait posé un Secret TLS
 * dans {@code graal-run}. Le service reste joignable dans le cluster par {@code continuous-job-<id du job>:8080}.
 *
 * <p>L'apiserver simulé n'accepte que les appels attendus : tout autre lui arrive en 404 et fait échouer l'appel.</p>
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
                .withMetadata(new ObjectMetaBuilder().withName("runkey-continuous-job").withUid("uid-du-deployment").build())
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
    @DisplayName("le Service seul, possédé par le Deployment ; aucun appel aux Ingresses (décision B, 2026-11-26)")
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
            assertThat(ref.getUid()).isEqualTo("uid-du-deployment");
        });
        assertThat(service.getMetadata().getLabels()).containsEntry("tenant_id", "energie-demo").containsEntry("run_id", "run-id");
        // Le point d'entrée documenté (backend/CLAUDE.md, ADR 0018) : continuous-job-<id du job>, port 8080.
        assertThat(service.getMetadata().getName()).isEqualTo("continuous-job-job-id");
        assertThat(service.getSpec().getPorts()).singleElement().satisfies(port -> assertThat(port.getPort()).isEqualTo(8080));
        assertThat(service.getSpec().getSelector()).containsEntry("app", "runkey-continuous-job");
    }

    @Test
    @DisplayName("Service refusé : le Deployment est supprimé par son nom et l'erreur remonte (aucun service à moitié déployé)")
    void aRefusedServiceDeletesTheDeployment() throws Exception {
        this.server.expect().post().withPath(SERVICES).andReturn(409, "{\"kind\":\"Status\",\"code\":409,\"reason\":\"AlreadyExists\"}").once();
        this.server.expect().delete().withPath(DEPLOYMENT).andReturn(200, "{}").once();

        assertThatThrownBy(() -> KubernetesJobSchedulerAdapter.deployContinuousCompanions(this.client, this.renderer, continuousRoot(), NAMESPACE, owner()))
                .isInstanceOf(RuntimeException.class);
        assertThat(requests()).extracting(r -> r.getMethod() + " " + r.getPath()).containsExactly("POST " + SERVICES, "DELETE " + DEPLOYMENT);
    }
}
