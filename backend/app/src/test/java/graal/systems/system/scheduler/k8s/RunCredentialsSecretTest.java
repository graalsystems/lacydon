// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.scheduler.k8s;

import graal.systems.core.Identity;
import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import graal.systems.system.FileLibrary;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.ResolvedLibrary;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.client.utils.Serialization;
import io.fabric8.mockwebserver.http.RecordedRequest;
import io.fabric8.kubernetes.api.model.batch.v1.JobBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.server.mock.KubernetesMockServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The run's Secret (R0.3): created AFTER the Job, with an ownerReference to it, so that the
 * Kubernetes garbage collector deletes it with its owner. The first version created it
 * without an owner: it survived the Job's TTL, the kill and the deletion (review of 2026-09-28).
 */
class RunCredentialsSecretTest {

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
    @DisplayName("the Secret belongs to the run's Job and carries its labels")
    void secretIsOwnedByTheRunJob() throws Exception {
        io.fabric8.kubernetes.api.model.batch.v1.Job owner = new JobBuilder()
                .withNewMetadata().withName("key-job").withNamespace("graal-run").withUid("job-uid").endMetadata().build();
        this.server.expect().post().withPath("/api/v1/namespaces/graal-run/secrets").andReturn(201, new Secret()).once();

        KubernetesJobSchedulerAdapter.createRunCredentialsSecret(this.client, tenant(), job(), run(), identity(), List.of(library()), "graal-run", "key", owner);

        RecordedRequest request = this.server.takeRequest();
        assertThat(request.getMethod()).isEqualTo("POST");
        Secret secret = Serialization.unmarshal(request.getUtf8Body(), Secret.class);
        assertThat(secret.getMetadata().getName()).isEqualTo("key-run-credentials");
        assertThat(secret.getMetadata().getOwnerReferences()).singleElement().satisfies(ref -> {
            assertThat(ref.getKind()).isEqualTo("Job");
            assertThat(ref.getApiVersion()).isEqualTo("batch/v1");
            assertThat(ref.getName()).isEqualTo("key-job");
            assertThat(ref.getUid()).isEqualTo("job-uid");
        });
        assertThat(secret.getMetadata().getLabels()).containsValues("energie-demo", "project-id", "job-id", "run-id");
        assertThat(secret.getStringData()).containsKeys("GRAAL_IDENTITY_ID", "GRAAL_IDENTITY_SECRET", "AWS_ACCESS_KEY_ID", "AWS_SECRET_ACCESS_KEY");
    }

    @Test
    @DisplayName("low-code run: the bucket's S3 credentials go into the run Secret (fix/lowcode-definition)")
    void lowCodeS3CredentialsGoToTheRunSecret() throws Exception {
        io.fabric8.kubernetes.api.model.batch.v1.Job owner = new JobBuilder()
                .withNewMetadata().withName("key-job").withNamespace("graal-run").withUid("job-uid").endMetadata().build();
        this.server.expect().post().withPath("/api/v1/namespaces/graal-run/secrets").andReturn(201, new Secret()).once();

        KubernetesJobSchedulerAdapter.createRunCredentialsSecret(this.client, tenant(), job(), run(), identity(), List.of(), "graal-run", "key", owner,
                java.util.Map.of("LOWCODE_S3_ACCESS_KEY_ID", "fake-access", "LOWCODE_S3_SECRET_ACCESS_KEY", "fake-secret"));

        Secret secret = Serialization.unmarshal(this.server.takeRequest().getUtf8Body(), Secret.class);
        assertThat(secret.getStringData()).containsOnlyKeys("GRAAL_IDENTITY_ID", "GRAAL_IDENTITY_SECRET",
                "LOWCODE_S3_ACCESS_KEY_ID", "LOWCODE_S3_SECRET_ACCESS_KEY");
        assertThat(secret.getMetadata().getOwnerReferences()).singleElement().satisfies(ref -> assertThat(ref.getUid()).isEqualTo("job-uid"));
    }

    @Test
    @DisplayName("SEC-4: the infrastructure's metrics credentials create the run Secret on their own (without identity)")
    void metricsCredentialsGoToTheRunSecret() throws Exception {
        graal.systems.system.Infrastructure infrastructure = new graal.systems.system.Infrastructure();
        Metadata m = new Metadata();
        m.any().put("metric-storage-username", "metrics");
        m.any().put("metric-storage-password", "password-metrics");
        infrastructure.setMetadata(m);
        java.util.Map<String, String> metrics = KubernetesJobSchedulerAdapter.metricsCredentials(infrastructure);
        assertThat(metrics).containsOnlyKeys("GRAAL_METRICS_USERNAME", "GRAAL_METRICS_PASSWORD");
        assertThat(KubernetesJobSchedulerAdapter.metricsCredentials(new graal.systems.system.Infrastructure())).isEmpty();

        io.fabric8.kubernetes.api.model.batch.v1.Job owner = new JobBuilder()
                .withNewMetadata().withName("key-job").withNamespace("graal-run").withUid("job-uid").endMetadata().build();
        this.server.expect().post().withPath("/api/v1/namespaces/graal-run/secrets").andReturn(201, new Secret()).once();

        KubernetesJobSchedulerAdapter.createRunCredentialsSecret(this.client, tenant(), job(), run(), null, List.of(), "graal-run", "key", owner,
                java.util.Map.of("LOWCODE_S3_ACCESS_KEY_ID", "ignored-without-identity"), metrics);

        Secret secret = Serialization.unmarshal(this.server.takeRequest().getUtf8Body(), Secret.class);
        assertThat(secret.getStringData()).containsOnlyKeys("GRAAL_METRICS_USERNAME", "GRAAL_METRICS_PASSWORD");
        assertThat(secret.getMetadata().getOwnerReferences()).singleElement().satisfies(ref -> assertThat(ref.getUid()).isEqualTo("job-uid"));
    }

    @Test
    @DisplayName("without an S3 library, no S3 credentials; without identity or library, no Secret")
    void onlyWhatTheRunNeeds() {
        assertThat(KubernetesJobSchedulerAdapter.runCredentials(tenant(), identity(), List.of()))
                .containsOnlyKeys("GRAAL_IDENTITY_ID", "GRAAL_IDENTITY_SECRET");
        assertThat(KubernetesJobSchedulerAdapter.runCredentialsSecret(tenant(), null, List.of(), "key")).isNull();

        io.fabric8.kubernetes.api.model.batch.v1.Job owner = new JobBuilder()
                .withNewMetadata().withName("key-job").withUid("job-uid").endMetadata().build();
        // No expectation: a POST would make the call fail (404 from the mock server).
        KubernetesJobSchedulerAdapter.createRunCredentialsSecret(this.client, tenant(), job(), run(), null, List.of(), "graal-run", "key", owner);
        assertThat(this.server.getRequestCount()).isZero();
    }

    private static Tenant tenant() {
        Tenant tenant = new Tenant();
        tenant.setId("energie-demo");
        Metadata m = new Metadata();
        m.any().put("libraries-blob-storage-type", "s3");
        m.any().put("libraries-blob-storage-access-id", "access_id");
        m.any().put("libraries-blob-storage-access-secret", "access_secret");
        tenant.setMetadata(m);
        return tenant;
    }

    private static Identity identity() {
        Identity identity = new Identity();
        identity.setId("identity-id");
        identity.setSecret("identity-secret");
        return identity;
    }

    private static ResolvedLibrary library() {
        FileLibrary library = new FileLibrary();
        library.setKey("jobs/code.py");
        ResolvedLibrary resolved = new ResolvedLibrary();
        resolved.setLibrary(library);
        resolved.setName("code.py");
        return resolved;
    }

    private static Job job() {
        Job job = new Job();
        job.setId("job-id");
        job.setProjectId("project-id");
        return job;
    }

    private static JobRun run() {
        JobRun run = new JobRun();
        run.setId("run-id");
        return run;
    }
}
