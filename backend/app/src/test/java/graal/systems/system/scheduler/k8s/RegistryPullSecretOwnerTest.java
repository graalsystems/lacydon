package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.system.Job;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.api.model.batch.v1.JobBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.server.mock.KubernetesMockServer;
import io.fabric8.kubernetes.client.utils.Serialization;
import io.fabric8.mockwebserver.http.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Lot L1 (ADR 0083 §1) : {@code <clé>-pull} porte une {@code ownerReference} vers le Job, contre un
 * apiserver simulé. Sans elle, le ramasse-miettes ne l'emporterait pas avec le run (règle 9).
 */
class RegistryPullSecretOwnerTest {

    private static final String NAMESPACE = "graal-run";

    private final KubernetesMockServer server = new KubernetesMockServer(false);
    private KubernetesClient client;

    @BeforeEach
    void start() {
        this.server.init();
        this.client = this.server.createClient();
        this.server.expect().post().withPath("/api/v1/namespaces/" + NAMESPACE + "/secrets")
                .andReturn(201, new Secret()).always();
    }

    @AfterEach
    void stop() {
        this.client.close();
        this.server.destroy();
    }

    private static Tenant tenant() {
        Tenant tenant = new Tenant();
        tenant.setId("t1");
        return tenant;
    }

    private static Job job() {
        Job job = new Job();
        job.setId("job-1");
        job.setProjectId("p1");
        return job;
    }

    @Test
    @DisplayName("<cle>-pull : dockerconfigjson, ownerReference vers le Job (nom, uid, kind), etiquettes du run")
    void pullSecretIsOwnedByTheJob() throws Exception {
        io.fabric8.kubernetes.api.model.batch.v1.Job owner = new JobBuilder().withNewMetadata().withName("runkey-job")
                .withUid("uid-123").endMetadata().build();

        RegistryPullSecret.create(this.client, tenant(), job(), "run-1", NAMESPACE, "runkey", owner,
                new RegistryPullSecret.Auth("registry.example.com", "robot", "pwd"));

        assertThat(this.server.getRequestCount()).isEqualTo(1);
        RecordedRequest request = this.server.takeRequest();
        assertThat(request.getMethod()).isEqualTo("POST");
        assertThat(request.getPath()).isEqualTo("/api/v1/namespaces/" + NAMESPACE + "/secrets");
        Secret secret = Serialization.unmarshal(request.getUtf8Body(), Secret.class);
        assertThat(secret.getMetadata().getName()).isEqualTo("runkey-pull");
        assertThat(secret.getType()).isEqualTo("kubernetes.io/dockerconfigjson");
        assertThat(secret.getMetadata().getOwnerReferences()).hasSize(1).first().satisfies(ref -> {
            assertThat(ref.getKind()).isEqualTo("Job");
            assertThat(ref.getApiVersion()).isEqualTo("batch/v1");
            assertThat(ref.getName()).isEqualTo("runkey-job");
            assertThat(ref.getUid()).isEqualTo("uid-123");
        });
        assertThat(secret.getMetadata().getLabels()).containsEntry("run_id", "run-1");
        assertThat(secret.getStringData()).containsOnlyKeys(".dockerconfigjson");
    }

    @Test
    @DisplayName("sans proprietaire (Job sans uid) : aucun Secret n'est cree, jamais un Secret orphelin")
    void noOwnerNoSecret() {
        RegistryPullSecret.create(this.client, tenant(), job(), "run-1", NAMESPACE, "runkey",
                new JobBuilder().withNewMetadata().withName("runkey-job").endMetadata().build(),
                new RegistryPullSecret.Auth("registry.example.com", "robot", "pwd"));

        assertThat(this.server.getRequestCount()).isZero();
    }
}
