package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Metadata;
import graal.systems.core.SharedConstants;
import graal.systems.core.Tenant;
import graal.systems.core.Usage;
import graal.systems.jdbc.cluster.LeaderElection;
import graal.systems.jdbc.cluster.ReplicaBus;
import graal.systems.k8s.KubernetesClientFactory;
import graal.systems.k8s.KubernetesUtils;
import graal.systems.k8s.NamespaceUtils;
import graal.systems.security.rbac.RbacService;
import graal.systems.system.BashOptions;
import graal.systems.system.JobRun;
import graal.systems.system.RunStatuses;
import graal.systems.system.adapter.EventRepositoryAdapter;
import graal.systems.system.adapter.InfrastructureRepositoryAdapter;
import graal.systems.system.adapter.JobRepositoryAdapter;
import graal.systems.system.adapter.NotificationRepositoryAdapter;
import graal.systems.system.adapter.TenantRegistryAdapter;
import graal.systems.system.adapter.UsageRepositoryAdapter;
import graal.systems.system.adapter.WorkflowRepositoryAdapter;
import graal.systems.system.domain.EventManager;
import graal.systems.system.port.LineageManagerInputPort;
import graal.systems.system.port.LowCodePreviewManagerInputPort;
import graal.systems.system.port.NotificationManagerInputPort;
import graal.systems.system.port.RunRetentionManagerInputPort;
import io.fabric8.kubernetes.api.model.Event;
import io.fabric8.kubernetes.api.model.EventBuilder;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.Mockito;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * The race of 2026-11-26 (1 time in 6 on dev, {@code dev/smoke/k2-dev.sh}): a run went {@code complete} without
 * {@code metadata.results}, set a few moments later. The {@code RunEventWatcher} emitted {@code prestop} AT
 * TERMINAL STATUS, then read the pod's log, then emitted {@code complete} with the results: a client that
 * read the run while the log was being read found it finished and without results.
 *
 * <p>The test bench: the REAL watcher and the REAL {@link EventManager}, a mocked database that holds the run like
 * the conditional UPDATE of {@code transitionRun}, and a client's reading at two instants — while the log is being read
 * (the race window) and after each write of the run (everything a {@code GET /jobs/{id}/runs/{id}} can ever
 * see). Red on the previous code: the reading during the log read sees {@code complete}, without results.</p>
 */
class RunResultsBeforeTerminalTest {

    private static final String NS = "graal-run";
    private static final String TENANT = SharedConstants.ADMIN_TENANT;
    private static final Instant AT = Instant.parse("2026-11-26T10:00:00Z");

    /** What a client reads from the run: its status and its results. */
    record Seen(String when, String status, Object results) {
    }

    private final KubernetesMockServer server = new KubernetesMockServer(new Context(), new MockWebServer(), new java.util.HashMap<>(),
            new KubernetesCrudDispatcher(), false);
    private KubernetesClient client;
    private RunEventWatcher watcher;
    private final Tenant tenant = new Tenant();

    /** The database: the run as {@code transitionRun} wrote it. */
    private String stored = "running";
    private boolean finished;
    private Metadata storedMetadata = new Metadata();
    private final List<Seen> seen = new CopyOnWriteArrayList<>();
    /** What the pod's log returns (the results of the GRAAL_RUN_RESULTS line, or nothing). */
    private Map<String, Object> published;

    @BeforeEach
    void start() {
        this.server.init();
        this.client = this.server.createClient();
        this.tenant.setId(TENANT);

        EventRepositoryAdapter events = Mockito.mock(EventRepositoryAdapter.class);
        when(events.createUniqueEventForObjectTypeAndId(any(), any())).thenAnswer(i -> Mono.just(i.getArgument(1)));
        JobRepositoryAdapter jobs = Mockito.mock(JobRepositoryAdapter.class);
        graal.systems.system.Job job = new graal.systems.system.Job();
        job.setId("job-1");
        job.setProjectId("p1");
        BashOptions options = new BashOptions();
        options.setInstanceType("small");
        job.setOptions(options);
        when(jobs.findJobByJobId(any(), Mockito.eq("job-1"))).thenReturn(Mono.just(job));
        // Each read returns the run AS IN THE DATABASE (a copy), like the R2DBC repository.
        when(jobs.findRunByJobIdAndRunId(any(), Mockito.eq("job-1"), Mockito.eq("run-1"))).thenAnswer(i -> Mono.fromSupplier(this::read));
        // The UPDATE … WHERE finished_at IS NULL AND (non-terminal status OR same status)
        // of R2dbcJobRepositoryAdapterImpl.
        when(jobs.transitionRun(any(), any(), any(), Mockito.anyBoolean())).thenAnswer(i -> {
            JobRun run = i.getArgument(2);
            boolean finishing = i.getArgument(3);
            boolean written = !this.finished && (!RunStatuses.isTerminal(this.stored) || this.stored.equalsIgnoreCase(run.getStatus()));
            if (written) {
                this.stored = run.getStatus();
                this.finished = finishing;
                this.storedMetadata = run.getMetadata() == null ? new Metadata() : copy(run.getMetadata());
                observe("after the write");
            }
            return Mono.just(written);
        });
        UsageRepositoryAdapter usages = Mockito.mock(UsageRepositoryAdapter.class);
        when(usages.createUsages(any(), anyList())).thenReturn(Mono.just(List.<Usage>of()));
        NotificationRepositoryAdapter notifications = Mockito.mock(NotificationRepositoryAdapter.class);
        when(notifications.completeJobRun(any(), any(), any(), any())).thenReturn(Mono.empty());
        when(notifications.failedJobRun(any(), any(), any(), any())).thenReturn(Mono.empty());
        RbacService rbac = Mockito.mock(RbacService.class);
        when(rbac.isPlatformAdministrator()).thenReturn(Mono.just(true));
        LowCodePreviewManagerInputPort previews = Mockito.mock(LowCodePreviewManagerInputPort.class);
        when(previews.completePreview(any(), any(), any(), any())).thenReturn(Mono.empty());
        EventManager manager = new EventManager(() -> AT, events, jobs, Mockito.mock(WorkflowRepositoryAdapter.class),
                Mockito.mock(NotificationManagerInputPort.class), usages, notifications, rbac,
                Mockito.mock(LineageManagerInputPort.class), previews, Mockito.mock(RunRetentionManagerInputPort.class));

        TenantRegistryAdapter tenants = Mockito.mock(TenantRegistryAdapter.class);
        when(tenants.findTenantById(anyString())).thenReturn(Mono.just(this.tenant));
        NamespaceUtils namespaces = Mockito.mock(NamespaceUtils.class);
        when(namespaces.isRunNamespace(NS)).thenReturn(true);
        this.watcher = new RunEventWatcher(Mockito.mock(KubernetesClientFactory.class), namespaces, tenants,
                Mockito.mock(InfrastructureRepositoryAdapter.class), manager, Mockito.mock(LeaderElection.class),
                Mockito.mock(ReplicaBus.class), false, 60, "", false) {
            @Override
            RunJournal journal(KubernetesClient client, String namespace, String jobId, String runId) {
                // The race window: a client reads the run WHILE the watcher reads the pod's log.
                observe("during the log read");
                return new RunJournal(published, Map.of());
            }
        };
    }

    @AfterEach
    void stop() {
        this.client.close();
        this.server.destroy();
    }

    private static Metadata copy(Metadata metadata) {
        Metadata copy = new Metadata();
        metadata.any().forEach(copy::set);
        return copy;
    }

    private JobRun read() {
        JobRun run = new JobRun();
        run.setId("run-1");
        run.setJobId("job-1");
        run.setProjectId("p1");
        run.setInfrastructureId("infra-1");
        run.setStatus(this.stored);
        run.setCreated(AT.minusSeconds(120));
        run.setStartedAt(AT.minusSeconds(60));
        run.setMetadata(copy(this.storedMetadata));
        return run;
    }

    private void observe(String when) {
        this.seen.add(new Seen(when, this.stored, this.storedMetadata.any().get("results")));
    }

    private void serveJob() {
        Job job = new JobBuilder().withNewMetadata().withNamespace(NS).withName("k-job")
                .addToLabels(KubernetesUtils.TENANT_ID, TENANT).addToLabels(KubernetesUtils.PROJECT_ID, "p1")
                .addToLabels(KubernetesUtils.JOB_ID, "job-1").addToLabels(KubernetesUtils.RUN_ID, "run-1").endMetadata().build();
        this.client.batch().v1().jobs().inNamespace(NS).resource(job).create();
    }

    private static Event jobEvent(String reason) {
        return new EventBuilder().withNewMetadata().withNamespace(NS).withName("e-" + reason).endMetadata()
                .withNewInvolvedObject().withKind("Job").withName("k-job").withNamespace(NS).endInvolvedObject()
                .withReason(reason).withMessage(reason)
                .withFirstTimestamp(DateTimeFormatter.ISO_INSTANT.format(AT.atOffset(ZoneOffset.UTC))).build();
    }

    @ParameterizedTest(name = "Job {0} → run {1}")
    @CsvSource({"Completed,complete", "BackoffLimitExceeded,failed", "DeadlineExceeded,failed", "PodFailurePolicy,failed"})
    @DisplayName("no reading sees a terminal status without the results the container published — neither during the log read, nor after any write")
    void neverTerminalWithoutResults(String reason, String status) {
        serveJob();
        this.published = Map.of("rows", 42, "principal", "run/p1@REALM");

        this.watcher.onEvent(this.client, jobEvent(reason));

        assertThat(this.seen).as("the watcher read the log and wrote the run").isNotEmpty();
        assertThat(this.seen).filteredOn(s -> RunStatuses.isTerminal(s.status()))
                .as("every terminal reading carries the results (the race: %s)", this.seen)
                .isNotEmpty()
                .allSatisfy(s -> assertThat(s.results()).isEqualTo(Map.of("rows", 42, "principal", "run/p1@REALM")));
        assertThat(this.seen).filteredOn(s -> s.when().startsWith("pendant"))
                .allSatisfy(s -> assertThat(RunStatuses.isTerminal(s.status())).as("status during the log read: %s", s.status()).isFalse());
        assertThat(this.stored).isEqualTo(status);
        assertThat(this.finished).isTrue();
    }

    @ParameterizedTest(name = "Job {0} → run {1}, without results")
    @CsvSource({"Completed,complete", "BackoffLimitExceeded,failed"})
    @DisplayName("a container that publishes NO result: the run still ends, without results")
    void aRunWithoutResultsStillEnds(String reason, String status) {
        serveJob();
        this.published = null;

        this.watcher.onEvent(this.client, jobEvent(reason));

        assertThat(this.stored).isEqualTo(status);
        assertThat(this.finished).isTrue();
        assertThat(this.storedMetadata.any().get("results")).isNull();
        assertThat(this.seen).filteredOn(s -> s.when().startsWith("pendant"))
                .allSatisfy(s -> assertThat(RunStatuses.isTerminal(s.status())).isFalse());
    }
}
