package graal.systems.system.scheduler.planning;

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
import graal.systems.system.Job;
import graal.systems.system.Notifications;
import graal.systems.system.Sla;
import graal.systems.system.TeamsNotification;
import graal.systems.system.adapter.JobRepositoryAdapter;
import graal.systems.system.adapter.SlaRepositoryAdapter;
import graal.systems.system.adapter.SlaRepositoryAdapter.Kind;
import graal.systems.system.adapter.SlaRepositoryAdapter.OpenAlert;
import graal.systems.system.adapter.SlaRepositoryAdapter.Target;
import graal.systems.system.adapter.SlaRepositoryAdapter.Window;
import graal.systems.system.adapter.TenantRegistryAdapter;
import graal.systems.system.adapter.WorkflowRepositoryAdapter;
import graal.systems.system.domain.RunStatistics;
import graal.systems.system.port.NotificationManagerInputPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/** L'évaluation planifiée de service à horloge injectée (lot L5, 2026-10-21) : alerte, dé-duplication, reprise. */
class SlaMonitorTest {

    private static final Instant T0 = Instant.parse("2026-10-21T12:00:00Z");

    private SlaRepositoryAdapter slas;
    private NotificationManagerInputPort notifier;
    private SlaMonitor monitor;
    private final AtomicReference<Window> window = new AtomicReference<>();
    private final Set<String> open = new HashSet<>();

    @BeforeEach
    void setUp() {
        this.slas = Mockito.mock(SlaRepositoryAdapter.class);
        this.notifier = Mockito.mock(NotificationManagerInputPort.class);
        JobRepositoryAdapter jobs = Mockito.mock(JobRepositoryAdapter.class);
        TenantRegistryAdapter tenants = Mockito.mock(TenantRegistryAdapter.class);
        Tenant tenant = new Tenant();
        tenant.setId("t1");
        Mockito.when(tenants.findTenantById("t1")).thenReturn(Mono.just(tenant));
        Job job = new Job();
        job.setId("j1");
        job.setName("nightly");
        job.setProjectId("p1");
        job.setTimeoutSeconds(3600L);
        Sla sla = new Sla();
        sla.setMaxAgeSeconds(3600L);
        job.setSla(sla);
        TeamsNotification teams = new TeamsNotification();
        teams.setSecret("secret-id");
        Notifications notifications = new Notifications();
        notifications.setOnAlert(List.of(teams));
        job.setNotifications(notifications);
        Mockito.when(jobs.findJobByJobId(ArgumentMatchers.any(), ArgumentMatchers.eq("j1"))).thenReturn(Mono.just(job));
        Mockito.when(this.slas.findTargetsWithSla()).thenReturn(Flux.just(new Target("t1", Kind.JOB, "j1")));
        Mockito.when(this.slas.window(ArgumentMatchers.eq("t1"), ArgumentMatchers.eq(Kind.JOB), ArgumentMatchers.eq("j1"), ArgumentMatchers.any()))
                .thenAnswer(i -> Mono.just(this.window.get()));
        Mockito.when(this.slas.findOpenAlerts("t1", Kind.JOB, "j1"))
                .thenAnswer(i -> Flux.fromIterable(this.open).map(t -> new OpenAlert(t, T0)));
        Mockito.when(this.slas.openAlert(ArgumentMatchers.eq("t1"), ArgumentMatchers.eq(Kind.JOB), ArgumentMatchers.eq("j1"),
                ArgumentMatchers.anyString(), ArgumentMatchers.any())).thenAnswer(i -> Mono.just(this.open.add(i.getArgument(3))));
        Mockito.when(this.slas.closeAlert(ArgumentMatchers.eq("t1"), ArgumentMatchers.eq(Kind.JOB), ArgumentMatchers.eq("j1"),
                ArgumentMatchers.anyString())).thenAnswer(i -> Mono.just(this.open.remove((String) i.getArgument(3))));
        this.monitor = new SlaMonitor(this.slas, jobs, Mockito.mock(WorkflowRepositoryAdapter.class), tenants, this.notifier,
                LeaderElection.ALWAYS, () -> T0, Duration.ofMinutes(1), 30, "https://issuer.test", "https://app.test");
    }

    private Window lateWindow() {
        return new Window(List.<graal.systems.system.FinishedRun>of(), T0.minusSeconds(7200), false, null);
    }

    private Window healthyWindow(Instant now) {
        return new Window(List.<graal.systems.system.FinishedRun>of(), now.minusSeconds(60), false, null);
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> sent(int times) {
        ArgumentCaptor<Map<String, Object>> payload = ArgumentCaptor.forClass(Map.class);
        Mockito.verify(this.notifier, Mockito.times(times)).onAlert(ArgumentMatchers.anyList(), ArgumentMatchers.any(), payload.capture());
        return payload.getAllValues();
    }

    @Test
    @DisplayName("retard : une alerte, puis aucune tant que la condition tient (dé-dup), puis une reprise")
    void lateDedupAndRecovery() {
        this.window.set(lateWindow());
        assertThat(this.monitor.sweep(T0).block()).isEqualTo(1L);
        assertThat(this.monitor.sweep(T0.plusSeconds(60)).block()).isZero();
        assertThat(this.monitor.sweep(T0.plusSeconds(120)).block()).isZero();
        List<Map<String, Object>> first = sent(1);
        assertThat(first.get(0)).containsEntry("status", "late").containsEntry("job_id", "j1");

        this.window.set(healthyWindow(T0.plusSeconds(180)));
        assertThat(this.monitor.sweep(T0.plusSeconds(180)).block()).isEqualTo(1L);
        assertThat(this.open).isEmpty();
        assertThat(sent(2).get(1)).containsEntry("status", "recovered");
        // Rien de plus une fois la reprise notifiée.
        assertThat(this.monitor.sweep(T0.plusSeconds(240)).block()).isZero();
        sent(2);
    }

    @Test
    @DisplayName("une nouvelle alerte peut s'ouvrir après une reprise")
    void reopensAfterRecovery() {
        this.window.set(lateWindow());
        this.monitor.sweep(T0).block();
        this.window.set(healthyWindow(T0));
        this.monitor.sweep(T0.plusSeconds(60)).block();
        this.window.set(new Window(List.<graal.systems.system.FinishedRun>of(), T0.minusSeconds(9000), false, null));
        assertThat(this.monitor.sweep(T0.plusSeconds(120)).block()).isEqualTo(1L);
        sent(3);
    }

    @Test
    @DisplayName("une réplique qui n'est pas leader ne balaie pas")
    void notLeader() {
        SlaMonitor follower = new SlaMonitor(this.slas, Mockito.mock(JobRepositoryAdapter.class), Mockito.mock(WorkflowRepositoryAdapter.class),
                Mockito.mock(TenantRegistryAdapter.class), this.notifier, new LeaderElection() {
                    @Override
                    public boolean isLeader() {
                        return false;
                    }

                    @Override
                    public Flux<Boolean> leadership() {
                        return Flux.just(false);
                    }
                }, () -> T0, Duration.ofMinutes(1), 30, "https://issuer.test", "");
        assertThat(follower.sweep(T0).block()).isZero();
        Mockito.verifyNoInteractions(this.notifier);
    }
}
