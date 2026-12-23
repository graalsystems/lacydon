// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.domain;

import graal.systems.app.liquibase.GraalMigrations;
import graal.systems.core.Tenant;
import graal.systems.core.secrets.EncryptedMetadataTenantSecretStore;
import graal.systems.jdbc.cluster.ReplicaTestDatabase;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import graal.systems.system.Bucket;
import graal.systems.system.CronSchedule;
import graal.systems.system.Crons;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.PlannedJob;
import graal.systems.system.Project;
import graal.systems.system.StoredObject;
import graal.systems.system.Trigger;
import graal.systems.system.TriggerContext;
import graal.systems.system.TriggerEvent;
import graal.systems.system.adapter.BucketRepositoryAdapter;
import graal.systems.system.adapter.JobRepositoryAdapter;
import graal.systems.system.adapter.ProjectRepositoryAdapter;
import graal.systems.system.adapter.TenantRegistryAdapter;
import graal.systems.system.adapter.WorkflowRepositoryAdapter;
import graal.systems.system.port.BucketManagerInputPort;
import graal.systems.system.port.JobManagerInputPort;
import graal.systems.system.port.WorkflowManagerInputPort;
import graal.systems.system.storage.job.jdbc.R2dbcTriggerRepositoryAdapterImpl;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.core.io.DefaultResourceLoader;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;

/**
 * Event triggers (register F3.11, ADR 0046) against a REAL PostgreSQL migrated by
 * Liquibase (changelog {@code job-updates-1.19-triggers}) and the REAL tenant vault (sealed
 * webhook secret). Proven: a run's end launches the target, only once even if the event arrives
 * twice at the same time; a file's arrival launches the target, not the earlier files; a signed
 * call launches the target, a badly signed, stale or replayed call does not; permission above all.
 */
class TriggerManagerOnPostgresTest {

    private static final Instant NOW = Instant.parse("2026-10-10T12:00:00Z");
    private static ReplicaTestDatabase db;

    private final Tenant tenant = new Tenant();
    private TriggerManager manager;
    private R2dbcTriggerRepositoryAdapterImpl repository;
    private JobManagerInputPort jobManager;
    private BucketManagerInputPort bucketManager;
    private RbacService rbac;
    /** The scopes granted to the caller, as "type/id/action". */
    private final Set<String> granted = new CopyOnWriteArraySet<>();
    private final List<JobRun> lances = new CopyOnWriteArrayList<>();
    private final AtomicReference<List<StoredObject>> objects = new AtomicReference<>(List.of());
    private final AtomicReference<Instant> clock = new AtomicReference<>(NOW);

    @BeforeAll
    static void migrate() throws Exception {
        db = ReplicaTestDatabase.create("triggers");
        GraalMigrations migrations = new GraalMigrations(db.dataSource(), "graal", Map.of());
        migrations.setResourceLoader(new DefaultResourceLoader());
        migrations.afterPropertiesSet();
    }

    private static String scope(Scope s) {
        return s.getType() + "/" + s.getId() + "/" + s.getPermission();
    }

    @BeforeEach
    void before() {
        this.tenant.setId("t-" + UUID.randomUUID());
        this.repository = new R2dbcTriggerRepositoryAdapterImpl(db.newDatabaseClient());
        ProjectRepositoryAdapter projects = Mockito.mock(ProjectRepositoryAdapter.class);
        JobRepositoryAdapter jobs = Mockito.mock(JobRepositoryAdapter.class);
        BucketRepositoryAdapter buckets = Mockito.mock(BucketRepositoryAdapter.class);
        TenantRegistryAdapter tenants = Mockito.mock(TenantRegistryAdapter.class);
        this.jobManager = Mockito.mock(JobManagerInputPort.class);
        this.bucketManager = Mockito.mock(BucketManagerInputPort.class);
        this.rbac = Mockito.mock(RbacService.class);
        Project project = new Project();
        project.setId("p-1");
        Mockito.when(projects.findProjectById(any(), Mockito.eq("p-1"))).thenReturn(Mono.just(project));
        Mockito.when(projects.findProjectById(any(), Mockito.eq("p-x"))).thenReturn(Mono.empty());
        Mockito.when(jobs.findJobByJobId(any(), anyString())).thenAnswer(inv -> {
            String id = inv.getArgument(1);
            if (id.equals("job-unknown")) {
                return Mono.empty();
            }
            Job job = new Job();
            job.setId(id);
            job.setProjectId(id.equals("job-elsewhere") ? "p-2" : "p-1");
            CronSchedule cron = new CronSchedule();
            cron.setCron(Crons.parse("0 3 * * *"));
            cron.setTimezone(ZoneId.of("UTC"));
            cron.setInfrastructureId("infra-cron");
            job.setSchedule(cron);
            return Mono.just(job);
        });
        Bucket bucket = new Bucket();
        bucket.setId("bucket-1");
        Mockito.when(buckets.findBucketByBucketId(any(), Mockito.eq("bucket-1"))).thenReturn(Mono.just(bucket));
        Mockito.when(tenants.findTenantById(this.tenant.getId())).thenReturn(Mono.just(this.tenant));
        Mockito.when(this.rbac.hasAnyPermissions(any(), anyList())).thenAnswer(inv -> Mono.just(
                inv.<List<Scope>>getArgument(1).stream().map(TriggerManagerOnPostgresTest::scope).anyMatch(this.granted::contains)));
        Mockito.when(this.rbac.doIfAnyPermissions(any(), anyList(), any(Mono.class))).thenAnswer(inv ->
                inv.<List<Scope>>getArgument(1).stream().map(TriggerManagerOnPostgresTest::scope).anyMatch(this.granted::contains)
                        ? inv.getArgument(2) : Mono.error(new IllegalStateException("UNAUTHORIZED")));
        Mockito.when(this.jobManager.createRunForJob(any(), anyString(), any())).thenAnswer(inv -> {
            JobRun run = inv.getArgument(2);
            run.setId("run-" + UUID.randomUUID());
            run.setJobId(inv.getArgument(1));
            this.lances.add(run);
            return Mono.just(run);
        });
        Mockito.when(this.bucketManager.listObjects(any(), any(), any(), anyInt())).thenAnswer(inv -> Flux.fromIterable(this.objects.get()));
        this.manager = new TriggerManager(this.repository, projects, jobs, Mockito.mock(WorkflowRepositoryAdapter.class), buckets,
                tenants, this.jobManager, Mockito.mock(WorkflowManagerInputPort.class), this.bucketManager, this.rbac,
                new EncryptedMetadataTenantSecretStore("0123456789abcdef0123456789abcdef"), this.clock::get,
                Duration.ofMinutes(5), 1000, "http://localhost:8089");
        this.manager.setPublicUrl("https://app.graal.test/");
        // By default: the caller can launch in p-1, read the source job and the bucket.
        this.granted.addAll(List.of("project/p-1/" + "/run/create", "job/job-source/" + "/job/read", "bucket/bucket-1/" + "/bucket/read"));
    }

    private Trigger request(String type) {
        Trigger t = new Trigger();
        t.setName("t-" + type);
        t.setType(type);
        t.setTargetKind(PlannedJob.JOB);
        t.setTargetId("job-target");
        if (Trigger.RUN_COMPLETED.equals(type)) {
            t.setSourceKind(PlannedJob.JOB);
            t.setSourceId("job-source");
        } else if (Trigger.OBJECT_CREATED.equals(type)) {
            t.setSourceId("bucket-1");
            t.setPrefix("incoming/");
        }
        return t;
    }

    @Test
    @DisplayName("END OF A RUN: the target is launched under the system identity, with the event; two simultaneous deliveries → ONE run")
    void runEnd() {
        Trigger created = this.manager.createTrigger(this.tenant, "p-1", request(Trigger.RUN_COMPLETED)).block();
        assertThat(created.getInfrastructureId()).as("that of the target's cron").isEqualTo("infra-cron");
        assertThat(created.getStatuses()).containsExactly("complete");
        assertThat(created.getSecret()).isNull();

        this.manager.onRunFinished(this.tenant, PlannedJob.JOB, "job-source", "run-src-1", "failed", 0).block();
        assertThat(this.lances).as("status not listened to").isEmpty();

        Flux.merge(this.manager.onRunFinished(this.tenant, PlannedJob.JOB, "job-source", "run-src-2", "complete", 0).subscribeOn(Schedulers.parallel()),
                this.manager.onRunFinished(this.tenant, PlannedJob.JOB, "job-source", "run-src-2", "complete", 0).subscribeOn(Schedulers.parallel()))
                .blockLast(Duration.ofSeconds(10));
        assertThat(this.lances).hasSize(1);
        JobRun run = this.lances.getFirst();
        assertThat(run.getJobId()).isEqualTo("job-target");
        assertThat(run.getInfrastructureId()).isEqualTo("infra-cron");
        assertThat(TriggerContext.trigger(run)).contains(created.getId());
        assertThat(TriggerContext.event(run).orElseThrow()).contains("\"run_id\":\"run-src-2\"").contains("\"status\":\"complete\"");
        assertThat(this.manager.findEvents(this.tenant, created.getId()).collectList().block())
                .singleElement().satisfies(e -> {
                    assertThat(e.status()).isEqualTo(TriggerEvent.FIRED);
                    assertThat(e.runId()).isEqualTo(run.getId());
                });
        assertThat(this.repository.find(this.tenant, created.getId()).block().getLastFiredAt()).isEqualTo(NOW);
    }

    @Test
    @DisplayName("a chain of triggers stops at 10 links; a run never triggers its own target")
    void boundedString() {
        Trigger created = this.manager.createTrigger(this.tenant, "p-1", request(Trigger.RUN_COMPLETED)).block();
        this.manager.onRunFinished(this.tenant, PlannedJob.JOB, "job-source", "run-profond", "complete", TriggerManager.MAX_DEPTH).block();
        assertThat(this.lances).isEmpty();
        assertThat(this.manager.findEvents(this.tenant, created.getId()).blockFirst().status()).isEqualTo(TriggerEvent.FAILED);

        Trigger loop = request(Trigger.RUN_COMPLETED);
        loop.setSourceId("job-target");
        this.granted.add("job/job-target/" + "/job/read");
        assertThatThrownBy(() -> this.manager.createTrigger(this.tenant, "p-1", loop).block()).hasMessageContaining("TRIGGER_INVALID");
    }

    @Test
    @DisplayName("ARRIVAL OF A FILE: the objects present at creation launch nothing; a new object launches ONCE; rewritten (new ETag), it relaunches")
    void fileArrival() {
        Trigger created = this.manager.createTrigger(this.tenant, "p-1", request(Trigger.OBJECT_CREATED)).block();
        this.objects.set(List.of(new StoredObject("incoming/old.csv", "\"e1\"", 10L, NOW.minusSeconds(3600))));
        assertThat(this.manager.scanObjects(NOW).collectList().block()).as("baseline").isEmpty();
        assertThat(this.lances).isEmpty();

        this.objects.set(List.of(new StoredObject("incoming/old.csv", "\"e1\"", 10L, NOW.minusSeconds(3600)),
                new StoredObject("incoming/conso-2026-10-10.csv", "\"e2\"", 42L, NOW)));
        assertThat(this.manager.scanObjects(NOW).collectList().block()).hasSize(1);
        assertThat(this.manager.scanObjects(NOW).collectList().block()).as("already seen").isEmpty();
        assertThat(this.lances).hasSize(1);
        assertThat(TriggerContext.event(this.lances.getFirst()).orElseThrow())
                .contains("\"key\":\"incoming/conso-2026-10-10.csv\"").contains("\"bucket_id\":\"bucket-1\"").contains("\"size\":42");

        this.objects.set(List.of(new StoredObject("incoming/conso-2026-10-10.csv", "\"e3\"", 43L, NOW)));
        assertThat(this.manager.scanObjects(NOW).collectList().block()).as("rewritten").hasSize(1);
        assertThat(this.lances).hasSize(2);
        Mockito.verify(this.bucketManager, Mockito.atLeastOnce()).listObjects(any(), any(), Mockito.eq("incoming/"), anyInt());
    }

    @Test
    @DisplayName("WEBHOOK: signed → launched (202); badly signed, expired, other trigger → the SAME refusal; replayed → nothing (duplicate); secret sealed in the database, rotation")
    void webhook() throws Exception {
        Trigger created = this.manager.createTrigger(this.tenant, "p-1", request(Trigger.WEBHOOK)).block();
        String secret = created.getSecret();
        assertThat(secret).hasSize(64);
        assertThat(created.getHookUrl()).as("the PUBLIC URL, not the internal address")
                .isEqualTo("https://app.graal.test/api/v1/triggers/" + created.getId() + "/hooks");
        assertThat(this.repository.sealedSecret(this.tenant.getId(), created.getId()).block()).as("sealed in the database")
                .startsWith("enc:v2:").doesNotContain(secret);
        assertThat(this.manager.findTrigger(this.tenant, created.getId()).block().getSecret()).as("never read back").isNull();

        byte[] body = "{\"commit\":\"abc123\"}".getBytes(StandardCharsets.UTF_8);
        String ts = String.valueOf(NOW.getEpochSecond());
        String ok = TriggerManager.sign(secret, ts, body);

        TriggerEvent fired = this.manager.hook(created.getId(), ts, ok, "delivery-1", body).block();
        assertThat(fired.status()).isEqualTo(TriggerEvent.FIRED);
        assertThat(TriggerContext.event(this.lances.getFirst()).orElseThrow()).contains("\"commit\":\"abc123\"");
        assertThat(this.manager.hook(created.getId(), ts, ok, "delivery-1", body).block().status()).isEqualTo(TriggerEvent.DUPLICATE);
        assertThat(this.lances).hasSize(1);

        String old = String.valueOf(NOW.minusSeconds(600).getEpochSecond());
        for (Runnable refusal : List.<Runnable>of(
                () -> this.manager.hook(created.getId(), ts, TriggerManager.sign("other", ts, body), null, body).block(),
                () -> this.manager.hook(created.getId(), old, TriggerManager.sign(secret, old, body), null, body).block(),
                () -> this.manager.hook(created.getId(), ts, ok, null, "{\"commit\":\"x\"}".getBytes(StandardCharsets.UTF_8)).block(),
                () -> this.manager.hook("unknown", ts, ok, null, body).block(),
                () -> this.manager.hook(created.getId(), "not-a-number", ok, null, body).block())) {
            assertThatThrownBy(refusal::run).hasMessageContaining("TRIGGER_SIGNATURE_INVALID");
        }
        assertThat(this.lances).hasSize(1);

        Trigger rotated = this.manager.rotateSecret(this.tenant, created.getId()).block();
        assertThat(rotated.getSecret()).isNotEqualTo(secret);
        assertThatThrownBy(() -> this.manager.hook(created.getId(), ts, ok, "delivery-2", body).block())
                .as("the old secret is refused immediately").hasMessageContaining("TRIGGER_SIGNATURE_INVALID");
        assertThat(this.manager.hook(created.getId(), ts, TriggerManager.sign(rotated.getSecret(), ts, body), "delivery-2", body).block().status())
                .isEqualTo(TriggerEvent.FIRED);
    }

    @Test
    @DisplayName("PERMISSIONS: without /run/create on the project or the target → refusal BEFORE validation; unreadable source → 400; target from another project → 400; a disabled trigger launches nothing")
    void permissions() {
        this.granted.clear();
        Trigger invalid = request(Trigger.RUN_COMPLETED);
        invalid.setType("anything");
        assertThatThrownBy(() -> this.manager.createTrigger(this.tenant, "p-1", invalid).block()).hasMessageContaining("UNAUTHORIZED");

        this.granted.add("project/p-1/" + "/run/create");
        assertThatThrownBy(() -> this.manager.createTrigger(this.tenant, "p-1", request(Trigger.RUN_COMPLETED)).block())
                .as("the source is not readable by the caller").hasMessageContaining("TRIGGER_INVALID");
        assertThatThrownBy(() -> this.manager.createTrigger(this.tenant, "p-1", request(Trigger.OBJECT_CREATED)).block())
                .as("the bucket is not readable").hasMessageContaining("TRIGGER_INVALID");
        Trigger elsewhere = request(Trigger.WEBHOOK);
        elsewhere.setTargetId("job-elsewhere");
        assertThatThrownBy(() -> this.manager.createTrigger(this.tenant, "p-1", elsewhere).block()).hasMessageContaining("TRIGGER_INVALID");
        assertThatThrownBy(() -> this.manager.createTrigger(this.tenant, "p-x", request(Trigger.WEBHOOK)).block()).hasMessageContaining("PROJECT_NOT_FOUND");

        this.granted.add("job/job-source/" + "/job/read");
        Trigger t = this.manager.createTrigger(this.tenant, "p-1", request(Trigger.RUN_COMPLETED)).block();
        Trigger disabledTrigger = this.repository.find(this.tenant, t.getId()).block();
        disabledTrigger.setEnabled(false);
        this.manager.updateTrigger(this.tenant, this.repository.find(this.tenant, t.getId()).block(), disabledTrigger).block();
        this.manager.onRunFinished(this.tenant, PlannedJob.JOB, "job-source", "run-x", "complete", 0).block();
        assertThat(this.lances).isEmpty();

        Tenant another = new Tenant();
        another.setId("other");
        assertThat(this.manager.findTrigger(another, t.getId()).block()).as("another tenant").isNull();
        this.granted.clear();
        assertThat(this.manager.findTrigger(this.tenant, t.getId()).block()).as("without read permission: absent").isNull();
    }
}
