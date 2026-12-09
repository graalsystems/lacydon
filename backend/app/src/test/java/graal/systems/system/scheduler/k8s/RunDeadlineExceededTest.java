package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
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
import graal.systems.system.RunFailures;
import graal.systems.system.adapter.InfrastructureRepositoryAdapter;
import graal.systems.system.adapter.TenantRegistryAdapter;
import graal.systems.system.port.EventManagerInputPort;
import graal.systems.system.port.RunRetentionManagerInputPort;
import io.fabric8.kubernetes.api.model.Event;
import io.fabric8.kubernetes.api.model.EventBuilder;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.api.model.batch.v1.Job;
import io.fabric8.kubernetes.api.model.batch.v1.JobBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.server.mock.KubernetesCrudDispatcher;
import io.fabric8.kubernetes.client.server.mock.KubernetesMockServer;
import io.fabric8.mockwebserver.Context;
import io.fabric8.mockwebserver.MockWebServer;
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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * #1048 (2026-12-09) : un run coupé à sa durée maximale ({@code activeDeadlineSeconds} de son Job) finissait
 * {@code failed} sur « Oups... », sans raison, et avec un journal VIDE. Le contrôleur des Jobs supprime les pods à
 * l'échéance, puis pose {@code Failed} et émet {@code DeadlineExceeded} une fois qu'ils sont partis : à la lecture du
 * journal, plus aucun pod. Désormais l'événement {@code failed} porte {@code reason = DEADLINE_EXCEEDED} et
 * {@code max_duration_seconds}, et le journal lu à l'arrêt du conteneur principal ({@code Killing}) est repris.
 */
class RunDeadlineExceededTest {

    private static final String NS = "graal-run";
    private static final String JOB = "job-1";
    private static final String RUN = "run-1";
    private static final String KEY = Utils.sig40(JOB, RUN);

    private final KubernetesMockServer server = new KubernetesMockServer(new Context(), new MockWebServer(), new HashMap<>(),
            new KubernetesCrudDispatcher(), false);
    private KubernetesClient client;
    private EventManagerInputPort events;
    private RunEventWatcher watcher;
    /** Le journal que rendrait le pod principal ; {@code null} = plus de pod. */
    private final AtomicReference<RunEventWatcher.RunJournal> podJournal = new AtomicReference<>();

    @BeforeEach
    void start() {
        this.server.init();
        this.client = this.server.createClient();
        this.events = Mockito.mock(EventManagerInputPort.class);
        when(this.events.createEventForObjectTypeAndId(any(), any())).thenReturn(Mono.just(new graal.systems.system.Event()));
        NamespaceUtils namespaces = Mockito.mock(NamespaceUtils.class);
        when(namespaces.isRunNamespace(NS)).thenReturn(true);
        TenantRegistryAdapter tenants = Mockito.mock(TenantRegistryAdapter.class);
        Tenant tenant = new Tenant();
        tenant.setId(SharedConstants.ADMIN_TENANT);
        when(tenants.findTenantById(anyString())).thenReturn(Mono.just(tenant));
        this.watcher = new RunEventWatcher(Mockito.mock(KubernetesClientFactory.class), namespaces, tenants,
                Mockito.mock(InfrastructureRepositoryAdapter.class), this.events, Mockito.mock(LeaderElection.class),
                Mockito.mock(ReplicaBus.class), false, 60, "", false) {
            @Override
            RunJournal journal(KubernetesClient client, String namespace, String jobId, String runId) {
                // Le faux apiserver ne sert pas les journaux : le pod « parle » tant qu'il existe.
                boolean podExists = !client.pods().inNamespace(namespace).withLabel(KubernetesUtils.RUN_ID, runId).list().getItems().isEmpty();
                return podExists ? podJournal.get() : null;
            }
        };
    }

    @AfterEach
    void stop() {
        this.client.close();
        this.server.destroy();
    }

    private static Map<String, String> labels() {
        return Map.of(KubernetesUtils.TENANT_ID, SharedConstants.ADMIN_TENANT, KubernetesUtils.PROJECT_ID, "p1",
                KubernetesUtils.JOB_ID, JOB, KubernetesUtils.RUN_ID, RUN);
    }

    private void createJob(Long deadline, String failedReason) {
        JobBuilder job = new JobBuilder().withNewMetadata().withNamespace(NS).withName(KEY).withLabels(labels()).endMetadata()
                .withNewSpec().withActiveDeadlineSeconds(deadline).endSpec();
        if (failedReason != null) {
            job.withNewStatus().addNewCondition().withType("Failed").withStatus("True").withReason(failedReason).endCondition().endStatus();
        }
        Job built = job.build();
        this.client.batch().v1().jobs().inNamespace(NS).resource(built).create();
    }

    private void createPod() {
        Map<String, String> labels = new HashMap<>(labels());
        labels.put(KubernetesUtils.POD_TYPE, "main");
        this.client.pods().inNamespace(NS).resource(new PodBuilder().withNewMetadata().withNamespace(NS).withName(KEY + "-abcde")
                .withCreationTimestamp("2026-12-09T10:00:00Z").withLabels(labels).endMetadata().build()).create();
    }

    private void deletePod() {
        this.client.pods().inNamespace(NS).withName(KEY + "-abcde").delete();
    }

    private static Event event(String kind, String name, String reason, String message) {
        return new EventBuilder().withNewMetadata().withNamespace(NS).withName("e-" + reason).endMetadata()
                .withNewInvolvedObject().withKind(kind).withName(name).withNamespace(NS).endInvolvedObject()
                .withReason(reason).withMessage(message)
                .withFirstTimestamp(DateTimeFormatter.ISO_INSTANT.format(Instant.parse("2026-12-09T10:02:00Z").atOffset(ZoneOffset.UTC))).build();
    }

    private graal.systems.system.Event failedEvent() {
        ArgumentCaptor<graal.systems.system.Event> captor = ArgumentCaptor.forClass(graal.systems.system.Event.class);
        verify(this.events, Mockito.atLeast(0)).createEventForObjectTypeAndId(any(), captor.capture());
        List<graal.systems.system.Event> failed = captor.getAllValues().stream().filter(e -> "failed".equals(e.getType())).toList();
        assertThat(failed).hasSize(1);
        return failed.get(0);
    }

    @Test
    @DisplayName("échéance dépassée : l'événement failed dit DEADLINE_EXCEEDED et la durée max, et garde le journal lu à l'arrêt du conteneur")
    void deadlineExceededIsNamedAndKeepsTheLog() {
        createJob(120L, "DeadlineExceeded");
        createPod();
        this.podJournal.set(new RunEventWatcher.RunJournal(null, Map.of(), "2026-12-09T10:00:01Z avant la coupure\n", null));

        // Le contrôleur des Jobs supprime le pod : le kubelet arrête le conteneur principal.
        this.watcher.onEvent(this.client, event("Pod", KEY + "-abcde", "Killing", "Stopping container " + KEY + "-driver"));
        deletePod();
        // Puis, les pods partis, le Job est dit fini.
        this.watcher.onEvent(this.client, event("Job", KEY, "DeadlineExceeded", "Job was active longer than specified deadline"));

        graal.systems.system.Event failed = failedEvent();
        assertThat(failed.getMessage()).contains("maximum duration of 120 s").contains(RunFailures.DEADLINE_EXCEEDED).doesNotContain("Oups");
        assertThat(failed.getMetadata().any())
                .containsEntry(RunFailures.REASON, RunFailures.DEADLINE_EXCEEDED)
                .containsEntry(RunFailures.MAX_DURATION_SECONDS, 120L)
                .containsEntry(RunRetentionManagerInputPort.LOG, "2026-12-09T10:00:01Z avant la coupure\n");
        assertThat(this.watcher.stoppedJournals).as("repris une fois, puis oublié").isEmpty();
    }

    @Test
    @DisplayName("fin reprise de l'état du Job (événement « Failed » générique) : la condition DeadlineExceeded suffit")
    void conditionAloneNamesTheDeadline() {
        createJob(300L, "DeadlineExceeded");
        assertThat(this.watcher.deadlineExceeded(this.client, NS, JOB, RUN, "Failed"))
                .hasValueSatisfying(d -> assertThat(d.maxDurationSeconds()).isEqualTo(300L));
    }

    @Test
    @DisplayName("échec du code (BackoffLimitExceeded) : ni raison ni durée, le message reste « Oups... »")
    void anOrdinaryFailureCarriesNoReason() {
        createJob(120L, "BackoffLimitExceeded");
        this.watcher.onEvent(this.client, event("Job", KEY, "BackoffLimitExceeded", "Job has reached the specified backoff limit"));

        graal.systems.system.Event failed = failedEvent();
        assertThat(failed.getMessage()).isEqualTo("Oups...");
        assertThat(failed.getMetadata().any()).doesNotContainKeys(RunFailures.REASON, RunFailures.MAX_DURATION_SECONDS);
    }

    @Test
    @DisplayName("journal lu au pod à la fin : il l'emporte sur celui lu à l'arrêt")
    void aLiveJournalWinsOverTheKeptOne() {
        createJob(120L, "DeadlineExceeded");
        createPod();
        this.podJournal.set(new RunEventWatcher.RunJournal(null, Map.of(), "à l'arrêt\n", null));
        this.watcher.onEvent(this.client, event("Pod", KEY + "-abcde", "Killing", "Stopping container " + KEY + "-driver"));
        this.podJournal.set(new RunEventWatcher.RunJournal(null, Map.of(), "à l'arrêt\nà la fin\n", null));
        this.watcher.onEvent(this.client, event("Job", KEY, "DeadlineExceeded", "Job was active longer than specified deadline"));

        assertThat(failedEvent().getMetadata().any()).containsEntry(RunRetentionManagerInputPort.LOG, "à l'arrêt\nà la fin\n");
    }

    @Test
    @DisplayName("l'arrêt d'un conteneur annexe (sidecar) ne lit rien")
    void onlyTheMainContainerIsKept() {
        createPod();
        this.podJournal.set(new RunEventWatcher.RunJournal(null, Map.of(), "x\n", null));
        this.watcher.onEvent(this.client, event("Pod", KEY + "-abcde", "Killing", "Stopping container krb5-renew"));
        assertThat(this.watcher.stoppedJournals).isEmpty();
    }
}
