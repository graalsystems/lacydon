package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.SharedConstants;
import graal.systems.core.Tenant;
import graal.systems.core.Utils;
import graal.systems.jdbc.cluster.LeaderElection;
import graal.systems.jdbc.cluster.ReplicaBus;
import graal.systems.k8s.KubernetesClientFactory;
import graal.systems.k8s.KubernetesUtils;
import graal.systems.k8s.NamespaceUtils;
import graal.systems.system.adapter.InfrastructureRepositoryAdapter;
import graal.systems.system.adapter.TenantRegistryAdapter;
import graal.systems.system.port.EventManagerInputPort;
import io.fabric8.kubernetes.api.model.ContainerStateWaitingBuilder;
import io.fabric8.kubernetes.api.model.Event;
import io.fabric8.kubernetes.api.model.EventBuilder;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.server.mock.KubernetesMockServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Lot L1 (ADR 0083) : {@code <clé>-pull} est créé APRÈS le Job. Un {@code ErrImagePull} /
 * {@code ImagePullBackOff} du tout début est transitoire (Kubernetes relance le pull) : le run n'échoue
 * qu'une fois la borne passée.
 */
class RunEventWatcherImagePullTest {

    private static final String NAMESPACE = "graal-run";
    private static final String JOB = "job-1";
    private static final String RUN = "run-1";
    private static final Instant CREATED = Instant.parse("2026-10-21T10:00:00Z");

    private final KubernetesMockServer server = new KubernetesMockServer(false);
    private KubernetesClient client;
    private EventManagerInputPort events;
    private RunEventWatcher watcher;

    @BeforeEach
    void start() {
        this.server.init();
        this.client = this.server.createClient();
        this.events = Mockito.mock(EventManagerInputPort.class);
        when(this.events.createEventForObjectTypeAndId(any(), any())).thenReturn(Mono.just(new graal.systems.system.Event()));
        NamespaceUtils namespaces = Mockito.mock(NamespaceUtils.class);
        when(namespaces.isRunNamespace(NAMESPACE)).thenReturn(true);
        TenantRegistryAdapter tenants = Mockito.mock(TenantRegistryAdapter.class);
        Tenant tenant = new Tenant();
        tenant.setId(SharedConstants.ADMIN_TENANT);
        when(tenants.findTenantById(anyString())).thenReturn(Mono.just(tenant));
        this.watcher = new RunEventWatcher(Mockito.mock(KubernetesClientFactory.class), namespaces, tenants,
                Mockito.mock(InfrastructureRepositoryAdapter.class), this.events, Mockito.mock(LeaderElection.class),
                Mockito.mock(ReplicaBus.class), false, 60, "", false);
    }

    @AfterEach
    void stop() {
        this.client.close();
        this.server.destroy();
    }

    private static Pod pod(String waitingReason, Instant created) {
        PodBuilder builder = new PodBuilder().withNewMetadata().withNamespace(NAMESPACE).withName("pod-1")
                .withCreationTimestamp(DateTimeFormatter.ISO_INSTANT.format(created))
                .addToLabels(KubernetesUtils.TENANT_ID, SharedConstants.ADMIN_TENANT)
                .addToLabels(KubernetesUtils.PROJECT_ID, "p1")
                .addToLabels(KubernetesUtils.JOB_ID, JOB)
                .addToLabels(KubernetesUtils.RUN_ID, RUN)
                .addToLabels(KubernetesUtils.POD_TYPE, "main")
                .endMetadata();
        if (waitingReason != null) {
            builder.withNewStatus().addNewContainerStatus().withName("c")
                    .withNewState().withWaiting(new ContainerStateWaitingBuilder().withReason(waitingReason).build()).endState()
                    .endContainerStatus().endStatus();
        }
        return builder.build();
    }

    private Event event(String reason, Instant at) {
        return new EventBuilder().withNewMetadata().withNamespace(NAMESPACE).withName("e1").endMetadata()
                .withNewInvolvedObject().withKind("Pod").withName("pod-1").withNamespace(NAMESPACE).endInvolvedObject()
                .withReason(reason).withMessage("Failed to pull image \"x\": unauthorized")
                .withFirstTimestamp(DateTimeFormatter.ISO_INSTANT.format(at.atOffset(ZoneOffset.UTC))).build();
    }

    private void servePod(Pod pod) {
        this.server.expect().get().withPath("/api/v1/namespaces/" + NAMESPACE + "/pods/pod-1").andReturn(200, pod).always();
    }

    private List<String> emittedTypes() {
        ArgumentCaptor<graal.systems.system.Event> captor = ArgumentCaptor.forClass(graal.systems.system.Event.class);
        verify(this.events, Mockito.atLeast(0)).createEventForObjectTypeAndId(any(), captor.capture());
        return captor.getAllValues().stream().map(graal.systems.system.Event::getType).toList();
    }

    @Test
    @DisplayName("detection : ErrImagePull et ImagePullBackOff sont des echecs de pull, pas un conteneur qui attend autre chose")
    void detectsPullFailures() {
        assertThat(RunEventWatcher.isPullFailure(pod("ErrImagePull", CREATED))).isTrue();
        assertThat(RunEventWatcher.isPullFailure(pod("ImagePullBackOff", CREATED))).isTrue();
        assertThat(RunEventWatcher.isPullFailure(pod("ContainerCreating", CREATED))).isFalse();
        assertThat(RunEventWatcher.isPullFailure(pod(null, CREATED))).isFalse();
    }

    @Test
    @DisplayName("borne : transitoire avant 120 s, definitif a partir de 120 s")
    void graceIsBounded() {
        Pod pod = pod("ErrImagePull", CREATED);
        assertThat(RunEventWatcher.pullGraceElapsed(pod, CREATED.plusSeconds(5), Duration.ofSeconds(120))).isFalse();
        assertThat(RunEventWatcher.pullGraceElapsed(pod, CREATED.plusSeconds(119), Duration.ofSeconds(120))).isFalse();
        assertThat(RunEventWatcher.pullGraceElapsed(pod, CREATED.plusSeconds(120), Duration.ofSeconds(120))).isTrue();
    }

    @Test
    @DisplayName("ErrImagePull juste apres la creation du pod : aucun evenement d'echec, le Job n'est pas supprime")
    void transientPullFailureDoesNotFailTheRun() {
        servePod(pod("ErrImagePull", CREATED));

        this.watcher.onEvent(this.client, event("Failed", CREATED.plusSeconds(3)));
        this.watcher.onEvent(this.client, event("BackOff", CREATED.plusSeconds(20)));

        verify(this.events, never()).createEventForObjectTypeAndId(any(), any());
        assertThat(this.server.getRequestCount()).as("seulement les lectures du pod").isEqualTo(2);
    }

    @Test
    @DisplayName("ImagePullBackOff apres la borne : le run echoue (failed) et le Job du driver est supprime")
    void persistentPullFailureFailsTheRun() throws Exception {
        servePod(pod("ImagePullBackOff", CREATED));
        this.server.expect().delete().withPath("/apis/batch/v1/namespaces/" + NAMESPACE + "/jobs/" + Utils.sig40(JOB, RUN) + "-job")
                .andReturn(200, new io.fabric8.kubernetes.api.model.batch.v1.JobBuilder().withNewMetadata().withName("x").endMetadata().build()).always();

        this.watcher.onEvent(this.client, event("BackOff", CREATED.plusSeconds(300)));

        assertThat(emittedTypes()).containsExactly("prestop", "failed");
        boolean deleted = false;
        for (int i = this.server.getRequestCount(); i > 0; i--) {
            if ("DELETE".equals(this.server.takeRequest().getMethod())) {
                deleted = true;
            }
        }
        assertThat(deleted).isTrue();
    }
}
