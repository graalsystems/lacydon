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
import graal.systems.jdbc.cluster.LeaderElection;
import graal.systems.jdbc.cluster.ReplicaBus;
import graal.systems.k8s.KubernetesClientFactory;
import graal.systems.k8s.KubernetesUtils;
import graal.systems.k8s.NamespaceUtils;
import graal.systems.system.JobRun;
import graal.systems.system.adapter.InfrastructureRepositoryAdapter;
import graal.systems.system.adapter.TenantRegistryAdapter;
import graal.systems.system.port.EventManagerInputPort;
import io.fabric8.kubernetes.api.model.batch.v1.Job;
import io.fabric8.kubernetes.api.model.batch.v1.JobBuilder;
import io.fabric8.kubernetes.api.model.batch.v1.JobList;
import io.fabric8.kubernetes.client.KubernetesClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Reconciliation (2026-10-27): a run whose Job disappeared without an end event (Job deleted outside graal)
 * stayed {@code running} forever and blocked its workflow ({@code max_active_runs}). Measured on dev.
 */
class RunEventWatcherReconcileTest {

    private static final String NS = "graal-run";
    private static final Instant NOW = Instant.parse("2026-10-27T18:00:00Z");

    private EventManagerInputPort events;
    private RunEventWatcher watcher;
    private KubernetesClient client;
    @SuppressWarnings("unchecked")
    private final io.fabric8.kubernetes.client.dsl.MixedOperation<Job, JobList, io.fabric8.kubernetes.client.dsl.ScalableResource<Job>> jobs =
            Mockito.mock(io.fabric8.kubernetes.client.dsl.MixedOperation.class);
    @SuppressWarnings("unchecked")
    private final io.fabric8.kubernetes.client.dsl.NonNamespaceOperation<Job, JobList, io.fabric8.kubernetes.client.dsl.ScalableResource<Job>> jobsInNs =
            Mockito.mock(io.fabric8.kubernetes.client.dsl.NonNamespaceOperation.class);
    @SuppressWarnings("unchecked")
    private final io.fabric8.kubernetes.client.dsl.FilterWatchListDeletable<Job, JobList, io.fabric8.kubernetes.client.dsl.ScalableResource<Job>> filtered =
            Mockito.mock(io.fabric8.kubernetes.client.dsl.FilterWatchListDeletable.class);
    private final Tenant tenant = new Tenant();

    @BeforeEach
    void start() {
        this.tenant.setId("client360");
        this.events = Mockito.mock(EventManagerInputPort.class);
        when(this.events.createEventForObjectTypeAndId(any(), any())).thenAnswer(i -> Mono.just(i.getArgument(1)));
        TenantRegistryAdapter tenants = Mockito.mock(TenantRegistryAdapter.class);
        when(tenants.findTenantById(anyString())).thenReturn(Mono.just(this.tenant));
        this.watcher = new RunEventWatcher(Mockito.mock(KubernetesClientFactory.class), new NamespaceUtils(), tenants,
                Mockito.mock(InfrastructureRepositoryAdapter.class), this.events, Mockito.mock(LeaderElection.class),
                Mockito.mock(ReplicaBus.class), false, 60, "", false);
        // The mocked client returns mocked pod lists (neither empty nor readable): no waiting for results here
        // (RunEndJournalTest covers it).
        this.watcher.resultsWait = Duration.ZERO;
        this.client = Mockito.mock(KubernetesClient.class, Mockito.RETURNS_DEEP_STUBS);
        when(this.client.batch().v1().jobs()).thenReturn(this.jobs);
        when(this.jobs.inNamespace(NS)).thenReturn(this.jobsInNs);
        when(this.jobsInNs.withLabels(any())).thenReturn(this.filtered);
    }

    private static JobRun run(String status, Instant updated) {
        JobRun run = new JobRun();
        run.setId("run-1");
        run.setJobId("job-1");
        run.setProjectId("p1");
        run.setStatus(status);
        run.setUpdated(updated);
        return run;
    }

    private void serve(Job... jobs) {
        when(this.filtered.list()).thenReturn(new JobList("batch/v1", List.of(jobs), "JobList", null));
    }

    private static Job job(String condition) {
        JobBuilder b = new JobBuilder().withNewMetadata().withName("k-job")
                .addToLabels(KubernetesUtils.TENANT_ID, "client360").addToLabels(KubernetesUtils.PROJECT_ID, "p1")
                .addToLabels(KubernetesUtils.JOB_ID, "job-1").addToLabels(KubernetesUtils.RUN_ID, "run-1").endMetadata();
        if (condition != null) {
            b.withNewStatus().addNewCondition().withType(condition).withStatus("True")
                    .withLastTransitionTime("2026-10-27T17:00:00Z").endCondition().endStatus();
        }
        return b.build();
    }

    private List<graal.systems.system.Event> emitted() {
        ArgumentCaptor<graal.systems.system.Event> captor = ArgumentCaptor.forClass(graal.systems.system.Event.class);
        verify(this.events, Mockito.atLeast(0)).createEventForObjectTypeAndId(any(), captor.capture());
        return captor.getAllValues();
    }

    @Test
    @DisplayName("Job gone: the run fails, explicitly (prestop then failed)")
    void aRunWhoseJobIsGoneFails() {
        serve();
        this.watcher.reconcile(this.client, NS, this.tenant, run("running", NOW.minus(Duration.ofMinutes(30))), NOW);
        assertThat(emitted()).extracting(graal.systems.system.Event::getType).containsExactly("prestop", "failed");
        assertThat(emitted().get(1).getMessage()).contains("no longer exists");
    }

    @Test
    @DisplayName("Job finished without an event seen: the end the Job states, at its time")
    void aFinishedJobGivesItsOutcome() {
        serve(job("Complete"));
        this.watcher.reconcile(this.client, NS, this.tenant, run("running", NOW.minus(Duration.ofMinutes(30))), NOW);
        assertThat(emitted()).extracting(graal.systems.system.Event::getType).containsExactly("prestop", "complete");
        assertThat(emitted().get(1).getAt()).isEqualTo(Instant.parse("2026-10-27T17:00:00Z"));
    }

    @Test
    @DisplayName("Job condemned with its node lost (FailureTarget, never Failed): the run fails, at that time")
    void aJobCondemnedForLongFailsItsRun() {
        serve(job("FailureTarget"));
        this.watcher.reconcile(this.client, NS, this.tenant, run("running", NOW.minus(Duration.ofMinutes(30))), NOW);
        assertThat(emitted()).extracting(graal.systems.system.Event::getType).containsExactly("prestop", "failed");
        assertThat(emitted().get(1).getAt()).isEqualTo(Instant.parse("2026-10-27T17:00:00Z"));
    }

    @Test
    @DisplayName("Job just condemned: its pod is stopping, Failed is on its way")
    void aJobJustCondemnedIsLeftToEnd() {
        serve(job("FailureTarget"));
        this.watcher.reconcile(this.client, NS, this.tenant, run("running", NOW.minus(Duration.ofMinutes(90))), Instant.parse("2026-10-27T17:01:00Z"));
        assertThat(emitted()).isEmpty();
    }

    @Test
    @DisplayName("Job still active: nothing")
    void anActiveJobChangesNothing() {
        serve(job(null));
        this.watcher.reconcile(this.client, NS, this.tenant, run("running", NOW.minus(Duration.ofMinutes(30))), NOW);
        assertThat(emitted()).isEmpty();
    }

    private static graal.systems.system.RunWithJob with(JobRun run, graal.systems.system.Options options) {
        graal.systems.system.Job job = new graal.systems.system.Job();
        job.setOptions(options);
        graal.systems.system.RunWithJob r = new graal.systems.system.RunWithJob();
        r.setRun(run);
        r.setJob(job);
        return r;
    }

    private static graal.systems.system.RunWithJob with(JobRun run) {
        return with(run, new graal.systems.system.BashOptions());
    }

    @Test
    @DisplayName("out of scope: recent run, continuous, device, SQL job (without Kubernetes Job); unknown only after 15 min")
    void onlySettledJobRunsAreDue() {
        assertThat(RunEventWatcher.due(with(run("running", NOW.minus(Duration.ofMinutes(30)))), NOW)).isTrue();
        assertThat(RunEventWatcher.due(with(run("running", NOW.minus(Duration.ofMinutes(1)))), NOW)).isFalse();
        assertThat(RunEventWatcher.due(with(run("complete", NOW.minus(Duration.ofMinutes(30)))), NOW)).isFalse();
        assertThat(RunEventWatcher.due(with(run("running", NOW.minus(Duration.ofMinutes(30))), new graal.systems.system.SqlOptions()), NOW))
                .as("a SQL job has no Job: never judged on it").isFalse();
        JobRun continuous = run("running", NOW.minus(Duration.ofMinutes(30)));
        continuous.setContinuous(true);
        assertThat(RunEventWatcher.due(with(continuous), NOW)).isFalse();
        JobRun device = run("running", NOW.minus(Duration.ofMinutes(30)));
        device.setDeviceId("d1");
        assertThat(RunEventWatcher.due(with(device), NOW)).isFalse();
        JobRun launching = run("unknown", null);
        launching.setCreated(NOW.minus(Duration.ofMinutes(10)));
        assertThat(RunEventWatcher.due(with(launching), NOW)).as("launch possibly in progress").isFalse();
        launching.setCreated(NOW.minus(Duration.ofMinutes(20)));
        assertThat(RunEventWatcher.due(with(launching), NOW)).as("Job deleted before starting").isTrue();
    }
}
