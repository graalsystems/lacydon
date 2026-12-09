package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Metadata;
import graal.systems.core.SystemAuthentications;
import graal.systems.core.Tenant;
import graal.systems.core.Usage;
import graal.systems.security.rbac.RbacService;
import graal.systems.system.BashOptions;
import graal.systems.system.Event;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.adapter.EventRepositoryAdapter;
import graal.systems.system.adapter.JobRepositoryAdapter;
import graal.systems.system.adapter.NotificationRepositoryAdapter;
import graal.systems.system.adapter.UsageRepositoryAdapter;
import graal.systems.system.adapter.WorkflowRepositoryAdapter;
import graal.systems.system.port.LineageManagerInputPort;
import graal.systems.system.port.LowCodePreviewManagerInputPort;
import graal.systems.system.port.NotificationManagerInputPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;

/**
 * La durée FACTURÉE d'un run (2026-10-26, facturation à l'usage) : de son démarrage effectif (événement
 * {@code started}) à sa fin. Avant : de sa création ({@code launchRun}) à maintenant — la file d'attente,
 * le tirage de l'image et le Pending étaient facturés, et un run mort en ImagePullBackOff aussi.
 */
class RunUsageBillingTest {

    static final Instant NOW = Instant.parse("2026-10-26T10:00:00Z");

    EventRepositoryAdapter events;
    JobRepositoryAdapter jobs;
    UsageRepositoryAdapter usages;
    NotificationRepositoryAdapter notifications;
    EventManager manager;
    Tenant tenant;
    Job job;
    JobRun run;
    /** Le démarrage tel que la base le tient : transitionRun l'écrit par coalesce. */
    final List<Instant> storedStarts = new ArrayList<>();

    @BeforeEach
    void setUp() {
        this.events = Mockito.mock(EventRepositoryAdapter.class);
        this.jobs = Mockito.mock(JobRepositoryAdapter.class);
        this.usages = Mockito.mock(UsageRepositoryAdapter.class);
        this.notifications = Mockito.mock(NotificationRepositoryAdapter.class);
        RbacService rbac = Mockito.mock(RbacService.class);
        Mockito.when(rbac.isPlatformAdministrator()).thenReturn(Mono.just(true));
        LowCodePreviewManagerInputPort previews = Mockito.mock(LowCodePreviewManagerInputPort.class);
        Mockito.when(previews.completePreview(any(), any(), any(), any())).thenReturn(Mono.empty());
        this.manager = new EventManager(() -> NOW, this.events, this.jobs, Mockito.mock(WorkflowRepositoryAdapter.class),
                Mockito.mock(NotificationManagerInputPort.class), this.usages, this.notifications, rbac,
                Mockito.mock(LineageManagerInputPort.class), previews,
                Mockito.mock(graal.systems.system.port.RunRetentionManagerInputPort.class));
        Mockito.when(this.events.createUniqueEventForObjectTypeAndId(any(), any())).thenAnswer(call -> Mono.just(call.getArgument(1)));
        Mockito.when(this.events.findEventsForObjectTypeAndId(any(), any(), any())).thenReturn(Flux.empty());
        Mockito.when(this.usages.createUsages(any(), anyList())).thenReturn(Mono.just(List.<Usage>of()));
        Mockito.when(this.notifications.completeJobRun(any(), any(), any(), any())).thenReturn(Mono.empty());
        Mockito.when(this.notifications.failedJobRun(any(), any(), any(), any())).thenReturn(Mono.empty());
        Mockito.when(this.notifications.startedJobRun(any(), any(), any(), any())).thenReturn(Mono.empty());
        this.tenant = new Tenant();
        this.tenant.setId("tenant-a");
        this.job = new Job();
        this.job.setId("job-1");
        this.job.setProjectId("projet-1");
        BashOptions options = new BashOptions();
        options.setInstanceType("small");
        this.job.setOptions(options);
        Mockito.when(this.jobs.findJobByJobId(this.tenant, "job-1")).thenReturn(Mono.just(this.job));
        this.run = new JobRun();
        this.run.setId("run-1");
        this.run.setJobId("job-1");
        this.run.setInfrastructureId("infra-1");
        this.run.setStatus("unknown");
        this.run.setCreated(NOW.minusSeconds(3600));
        Mockito.when(this.jobs.findRunByJobIdAndRunId(this.tenant, "job-1", "run-1")).thenReturn(Mono.just(this.run));
        Mockito.when(this.jobs.transitionRun(any(), any(), any(), Mockito.anyBoolean())).thenAnswer(call -> {
            JobRun written = call.getArgument(2);
            this.storedStarts.add(written.getStartedAt());
            return Mono.just(true);
        });
    }

    private Event event(String type, String status, Instant at) {
        Event event = new Event();
        event.setTenantId("tenant-a");
        event.setObjectType("run");
        event.setObjectId("run-1");
        event.setType(type);
        event.setAt(at);
        Metadata metadata = new Metadata();
        metadata.set("job_id", "job-1");
        metadata.set("status", status);
        event.setMetadata(metadata);
        return event;
    }

    private void send(Event event) {
        SystemAuthentications.runAsSystem(this.manager.createEventForObjectTypeAndId(this.tenant, event), "tenant-a", null).block();
    }

    @SuppressWarnings("unchecked")
    private List<Usage> billed() {
        ArgumentCaptor<List<Usage>> captor = ArgumentCaptor.forClass(List.class);
        Mockito.verify(this.usages).createUsages(eq(this.tenant), captor.capture());
        return captor.getValue();
    }

    @Test
    @DisplayName("créé à 9 h, Job créé à 9 h 01 (prestart), conteneur lancé à 9 h 40, fini à 10 h : 20 minutes facturées, pas 60")
    void theQueueAndThePullAreNotBilled() {
        send(event("prestart", "running", NOW.minusSeconds(59 * 60)));
        assertThat(this.run.getStartedAt()).as("prestart : le pod attend encore").isNull();
        send(event("started", "running", NOW.minusSeconds(20 * 60)));
        assertThat(this.run.getStartedAt()).isEqualTo(NOW.minusSeconds(20 * 60));
        send(event("prestop", "complete", NOW));
        send(event("complete", "complete", NOW));

        assertThat(this.storedStarts).as("le démarrage part en base avec la transition qui le pose")
                .containsExactly(null, NOW.minusSeconds(20 * 60), NOW.minusSeconds(20 * 60), NOW.minusSeconds(20 * 60));
        List<Usage> usages = billed();
        assertThat(usages).hasSize(1);
        assertThat(usages.get(0).getQuantity()).isEqualTo(20L);
        assertThat(usages.get(0).getCreated()).as("daté de la fin du run").isEqualTo(NOW);
        assertThat(usages.get(0).getDimensions()).containsEntry("run_id", "run-1").containsEntry("project_id", "projet-1");
    }

    @Test
    @DisplayName("un second started (pod relancé) ne déplace pas le démarrage")
    void theFirstStartWins() {
        Event first = event("started", "running", NOW.minusSeconds(600));
        Event again = event("started", "running", NOW.minusSeconds(60));
        JobRun target = new JobRun();
        EventManager.markStarted(first, target, NOW);
        EventManager.markStarted(again, target, NOW);
        EventManager.markStarted(event("prestart", "running", NOW.minusSeconds(900)), new JobRun(), NOW);
        assertThat(target.getStartedAt()).isEqualTo(NOW.minusSeconds(600));
        JobRun noAt = new JobRun();
        EventManager.markStarted(event("started", "running", null), noAt, NOW);
        assertThat(noAt.getStartedAt()).as("événement sans heure : l'heure de la plateforme").isEqualTo(NOW);
    }

    @Test
    @DisplayName("ImagePullBackOff : le run échoue sans avoir démarré → 0 minute, aucune ligne d'usage")
    void aRunThatNeverStartedIsNotBilled() {
        Mockito.when(this.events.findEventsForObjectTypeAndId(this.tenant, "run", "run-1"))
                .thenReturn(Flux.just(event("prestart", "running", NOW.minusSeconds(3500))));
        send(event("prestart", "running", NOW.minusSeconds(3500)));
        send(event("failed", "failed", NOW));

        Mockito.verify(this.usages, Mockito.never()).createUsages(any(), anyList());
        Mockito.verify(this.notifications).failedJobRun(any(), any(), any(), any());
    }

    @Test
    @DisplayName("déploiement : run démarré par une réplique d'avant (started_at nul) → démarrage repris de son événement started")
    void theStartedEventIsTheFallbackDuringTheRollout() {
        Mockito.when(this.events.findEventsForObjectTypeAndId(this.tenant, "run", "run-1"))
                .thenReturn(Flux.just(event("prestart", "running", NOW.minusSeconds(3500)), event("started", "running", NOW.minusSeconds(300))));
        this.run.setStatus("running");
        send(event("complete", "complete", NOW));

        assertThat(billed().get(0).getQuantity()).isEqualTo(5L);
    }

    @Test
    @DisplayName("le run d'une étape de workflow est facturé avec workflow_id et workflow_run_id ; un run hors workflow sans")
    void aStepRunCarriesItsWorkflow() {
        JobRun step = new JobRun();
        step.setInfrastructureId("infra-1");
        Metadata metadata = new Metadata();
        metadata.set("graal.systems/workflow", "wf-1");
        metadata.set("graal.systems/workflow-run", "wr-1");
        step.setMetadata(metadata);

        List<Usage> usages = RunUsage.usages(this.job, step, "job-1", "run-9", NOW.minusSeconds(120), NOW);

        assertThat(usages).hasSize(1);
        assertThat(usages.get(0).getDimensions()).containsExactlyInAnyOrderEntriesOf(java.util.Map.of(
                "project_id", "projet-1", "job_id", "job-1", "run_id", "run-9",
                "workflow_id", "wf-1", "workflow_run_id", "wr-1", "instances", "1"));
        assertThat(RunUsage.usages(this.job, this.run, "job-1", "run-1", NOW.minusSeconds(120), NOW).get(0).getDimensions())
                .doesNotContainKeys("workflow_id", "workflow_run_id");
    }

    @Test
    @DisplayName("minutes facturées : arrondies à la minute supérieure, jamais négatives, 0 sans démarrage")
    void billedMinutes() {
        assertThat(RunUsage.billedMinutes(NOW, NOW.plusSeconds(61))).isEqualTo(2L);
        assertThat(RunUsage.billedMinutes(NOW, NOW.plusSeconds(1))).isEqualTo(1L);
        assertThat(RunUsage.billedMinutes(NOW, NOW)).isZero();
        assertThat(RunUsage.billedMinutes(NOW, NOW.minusSeconds(90))).as("fin avant le démarrage (horloges) : avant, |−90 s| = 2 min").isZero();
        assertThat(RunUsage.billedMinutes(null, NOW)).isZero();
        JobRun device = new JobRun();
        device.setDeviceId("device-1");
        assertThat(RunUsage.usages(this.job, device, "job-1", "run-1", NOW.minusSeconds(600), NOW)).as("device sans infrastructure").isEmpty();
    }
}
