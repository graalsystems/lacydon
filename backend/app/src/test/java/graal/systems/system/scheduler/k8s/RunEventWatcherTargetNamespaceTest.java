package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.KubernetesTarget;
import graal.systems.core.SharedConstants;
import graal.systems.core.Tenant;
import graal.systems.jdbc.cluster.LeaderElection;
import graal.systems.jdbc.cluster.ReplicaBus;
import graal.systems.k8s.KubernetesClientFactory;
import graal.systems.k8s.KubernetesUtils;
import graal.systems.k8s.NamespaceUtils;
import graal.systems.system.adapter.InfrastructureRepositoryAdapter;
import graal.systems.system.adapter.TenantRegistryAdapter;
import graal.systems.system.port.EventManagerInputPort;
import io.fabric8.kubernetes.api.model.Event;
import io.fabric8.kubernetes.api.model.EventBuilder;
import io.fabric8.kubernetes.api.model.batch.v1.Job;
import io.fabric8.kubernetes.api.model.batch.v1.JobBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.server.mock.KubernetesMockServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Le suivi des runs d'une cible à namespace (2026-10-23) : le watch regarde le namespace DE LA CIBLE et
 * accepte ses événements ; un événement de {@code graal.run.namespace} vu par ce watch est ignoré. Une
 * infrastructure PRIVÉE n'écrit que les runs de son locataire : un Job de son cluster portant les labels
 * d'un autre locataire n'écrit rien (son kubeconfig est posé par son locataire).
 */
class RunEventWatcherTargetNamespaceTest {

    private static final String TARGET_NAMESPACE = "equipe-data";
    private static final String PLATFORM_NAMESPACE = "graal-run";
    private static final Instant AT = Instant.parse("2026-10-23T10:00:00Z");

    private final KubernetesMockServer server = new KubernetesMockServer(false);
    private KubernetesClient client;
    private EventManagerInputPort events;
    private InfrastructureRepositoryAdapter infrastructures;
    private RunEventWatcher watcher;
    private KubernetesTarget target;

    @BeforeEach
    void start() {
        this.server.init();
        this.client = this.server.createClient();
        this.events = Mockito.mock(EventManagerInputPort.class);
        when(this.events.createEventForObjectTypeAndId(any(), any())).thenReturn(Mono.just(new graal.systems.system.Event()));
        NamespaceUtils namespaces = new NamespaceUtils();
        namespaces.setRunNamespace(PLATFORM_NAMESPACE);
        TenantRegistryAdapter tenants = Mockito.mock(TenantRegistryAdapter.class);
        when(tenants.findTenantById(anyString())).thenAnswer(i -> {
            Tenant tenant = new Tenant();
            tenant.setId(i.getArgument(0));
            return Mono.just(tenant);
        });
        this.infrastructures = Mockito.mock(InfrastructureRepositoryAdapter.class);
        this.watcher = new RunEventWatcher(Mockito.mock(KubernetesClientFactory.class), namespaces, tenants,
                this.infrastructures, this.events, Mockito.mock(LeaderElection.class),
                Mockito.mock(ReplicaBus.class), false, 60, "", false);
        this.target = new KubernetesTarget();
        this.target.setNamespace(TARGET_NAMESPACE);
    }

    @AfterEach
    void stop() {
        this.client.close();
        this.server.destroy();
    }

    private void serveJob(String namespace, String tenantId) {
        serveJob(namespace, "k-job", tenantId);
    }

    private void serveJob(String namespace, String name, String tenantId) {
        Job job = new JobBuilder().withNewMetadata().withNamespace(namespace).withName(name)
                .addToLabels(KubernetesUtils.TENANT_ID, tenantId)
                .addToLabels(KubernetesUtils.PROJECT_ID, "p1")
                .addToLabels(KubernetesUtils.JOB_ID, "job-1")
                .addToLabels(KubernetesUtils.RUN_ID, "run-1")
                .endMetadata().build();
        this.server.expect().get().withPath("/apis/batch/v1/namespaces/" + namespace + "/jobs/" + name).andReturn(200, job).always();
    }

    private static Event created(String namespace) {
        return created(namespace, "k-job");
    }

    private static Event created(String namespace, String name) {
        return new EventBuilder().withNewMetadata().withNamespace(namespace).withName("e-" + name).endMetadata()
                .withNewInvolvedObject().withKind("Job").withName(name).withNamespace(namespace).endInvolvedObject()
                .withReason("SuccessfulCreate").withMessage("Created pod: k-job-abcde")
                .withFirstTimestamp(DateTimeFormatter.ISO_INSTANT.format(AT.atOffset(ZoneOffset.UTC))).build();
    }

    private List<graal.systems.system.Event> emitted() {
        ArgumentCaptor<graal.systems.system.Event> captor = ArgumentCaptor.forClass(graal.systems.system.Event.class);
        verify(this.events, Mockito.atLeast(0)).createEventForObjectTypeAndId(any(), captor.capture());
        return captor.getAllValues();
    }

    @Test
    @DisplayName("le watch d'une cible à namespace traite les événements de CE namespace")
    void theWatchOfATargetFollowsItsNamespace() {
        serveJob(TARGET_NAMESPACE, "energie-demo");

        this.watcher.onEvent(this.client, created(TARGET_NAMESPACE), new RunEventWatcher.Scope("infra-suivie", this.target, TARGET_NAMESPACE, null));

        assertThat(emitted()).isNotEmpty().allSatisfy(e -> {
            assertThat(e.getObjectId()).isEqualTo("run-1");
            assertThat(e.getTenantId()).isEqualTo("energie-demo");
        });
    }

    @Test
    @DisplayName("un événement de graal.run.namespace vu par le watch d'une cible à namespace est ignoré")
    void anEventOfThePlatformNamespaceIsIgnoredByATargetWatch() {
        serveJob(PLATFORM_NAMESPACE, "energie-demo");

        this.watcher.onEvent(this.client, created(PLATFORM_NAMESPACE), new RunEventWatcher.Scope("infra-suivie", this.target, TARGET_NAMESPACE, null));

        assertThat(emitted()).isEmpty();
    }

    @Test
    @DisplayName("infrastructure privée : un Job aux labels d'un AUTRE locataire n'écrit rien chez lui ; ceux du sien, si")
    void aPrivateInfrastructureOnlyWritesTheRunsOfItsTenant() {
        serveJob(TARGET_NAMESPACE, "forge-job", "autre-locataire");
        serveJob(TARGET_NAMESPACE, "own-job", "energie-demo");
        RunEventWatcher.Scope privateInfrastructure = new RunEventWatcher.Scope("infra-suivie", this.target, TARGET_NAMESPACE, "energie-demo");

        this.watcher.onEvent(this.client, created(TARGET_NAMESPACE, "forge-job"), privateInfrastructure);
        assertThat(emitted()).as("labels forgés d'un autre locataire").isEmpty();

        this.watcher.onEvent(this.client, created(TARGET_NAMESPACE, "own-job"), privateInfrastructure);
        assertThat(emitted()).isNotEmpty().allSatisfy(e -> assertThat(e.getTenantId()).isEqualTo("energie-demo"));
    }

    @Test
    @DisplayName("le propriétaire lu en base : globale ou du locataire plateforme = tous ; privée = le sien ; disparue = aucun")
    void theAcceptedTenantComesFromTheOwnerOfTheInfrastructure() {
        when(this.infrastructures.findOwnerTenantId(eq("globale"))).thenReturn(Mono.just(""));
        when(this.infrastructures.findOwnerTenantId(eq("plateforme"))).thenReturn(Mono.just(SharedConstants.ADMIN_TENANT));
        when(this.infrastructures.findOwnerTenantId(eq("privee"))).thenReturn(Mono.just("energie-demo"));
        when(this.infrastructures.findOwnerTenantId(eq("disparue"))).thenReturn(Mono.empty());

        assertThat(this.watcher.acceptedTenant("globale")).isNull();
        assertThat(this.watcher.acceptedTenant("plateforme")).isNull();
        assertThat(this.watcher.acceptedTenant("privee")).isEqualTo("energie-demo");
        assertThat(this.watcher.acceptedTenant("disparue")).isEqualTo(RunEventWatcher.NOBODY);
        assertThat(new RunEventWatcher.Scope("infra-suivie", this.target, TARGET_NAMESPACE, RunEventWatcher.NOBODY).accepts("energie-demo")).isFalse();
    }

    @Test
    @DisplayName("un run lancé sur UNE AUTRE infrastructure n'est pas écrit par ce watch (labels forgés sur le cluster suivi)")
    void aRunLaunchedElsewhereIsIgnored() {
        graal.systems.system.adapter.JobRepositoryAdapter runs = Mockito.mock(graal.systems.system.adapter.JobRepositoryAdapter.class);
        this.watcher.setJobRepositoryAdapter(runs);
        graal.systems.system.JobRun elsewhere = new graal.systems.system.JobRun();
        elsewhere.setId("run-1");
        elsewhere.setInfrastructureId("autre-infra");
        graal.systems.system.JobRun here = new graal.systems.system.JobRun();
        here.setId("run-2");
        here.setInfrastructureId("infra-suivie");
        here.setProjectId("projet-du-run");
        when(runs.findRunByJobIdAndRunId(any(), eq("job-1"), eq("run-1"))).thenReturn(Mono.just(elsewhere));
        when(runs.findRunByJobIdAndRunId(any(), eq("job-1"), eq("run-2"))).thenReturn(Mono.just(here));
        serveJob(TARGET_NAMESPACE, "k-job", "energie-demo");
        Job other = new JobBuilder().withNewMetadata().withNamespace(TARGET_NAMESPACE).withName("k-job-2")
                .addToLabels(KubernetesUtils.TENANT_ID, "energie-demo")
                .addToLabels(KubernetesUtils.PROJECT_ID, "p1")
                .addToLabels(KubernetesUtils.JOB_ID, "job-1")
                .addToLabels(KubernetesUtils.RUN_ID, "run-2")
                .endMetadata().build();
        this.server.expect().get().withPath("/apis/batch/v1/namespaces/" + TARGET_NAMESPACE + "/jobs/k-job-2").andReturn(200, other).always();
        RunEventWatcher.Scope scope = new RunEventWatcher.Scope("infra-suivie", this.target, TARGET_NAMESPACE, null);

        this.watcher.onEvent(this.client, created(TARGET_NAMESPACE, "k-job"), scope);
        assertThat(emitted()).as("run-1 lancé sur autre-infra").isEmpty();

        this.watcher.onEvent(this.client, created(TARGET_NAMESPACE, "k-job-2"), scope);
        assertThat(emitted()).isNotEmpty().allSatisfy(e -> {
            assertThat(e.getObjectId()).isEqualTo("run-2");
            // Contre-revue (H) : le projet écrit est celui du run en base, pas le label `p1` du Job.
            assertThat(e.getMetadata().any().get(KubernetesUtils.PROJECT_ID)).isEqualTo("projet-du-run");
        });
    }
}
