// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.domain;

import graal.systems.app.liquibase.GraalMigrations;
import graal.systems.core.FeatureDisabledException;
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
import graal.systems.system.StandardErrorCodes;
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
import org.mockito.AdditionalAnswers;
import org.mockito.Mockito;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.r2dbc.core.DatabaseClient;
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
    private DatabaseClient databaseClient;
    private java.util.function.IntFunction<TriggerManager> managerWithLimit;
    private final AtomicReference<RuntimeException> listingFails = new AtomicReference<>();
    /** Above 0: the listing fails after that many objects. */
    private final AtomicReference<Integer> listingBreaksAfter = new AtomicReference<>(0);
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
        // Only counts the statements: every one goes through DatabaseClient#sql.
        DatabaseClient real = db.newDatabaseClient();
        this.databaseClient = Mockito.mock(DatabaseClient.class, AdditionalAnswers.delegatesTo(real));
        this.repository = new R2dbcTriggerRepositoryAdapterImpl(this.databaseClient);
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
        Mockito.when(this.bucketManager.findBucketByBucketId(any(), Mockito.eq("bucket-1"))).thenReturn(Mono.just(bucket));
        Mockito.when(this.bucketManager.listObjects(any(), any(), any(), anyInt())).thenAnswer(inv -> Flux.defer(() ->
                this.listingFails.get() != null ? Flux.error(this.listingFails.get())
                        : this.listingBreaksAfter.get() > 0
                        ? Flux.fromIterable(this.objects.get()).take(this.listingBreaksAfter.get()).concatWith(Flux.error(new IllegalStateException("broken")))
                        : Flux.fromIterable(this.objects.get()).take(inv.<Integer>getArgument(3))));
        this.managerWithLimit = limit -> new TriggerManager(this.repository, projects, jobs, Mockito.mock(WorkflowRepositoryAdapter.class),
                buckets, tenants, this.jobManager, Mockito.mock(WorkflowManagerInputPort.class), this.bucketManager, this.rbac,
                new EncryptedMetadataTenantSecretStore("0123456789abcdef0123456789abcdef"), this.clock::get,
                Duration.ofMinutes(5), limit, "http://localhost:8089");
        this.manager = this.managerWithLimit.apply(100_000);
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
    @DisplayName("a launch that fails: the API's own message is kept, the text of any other exception is not shown")
    void launchFailureMessage() {
        Trigger created = this.manager.createTrigger(this.tenant, "p-1", request(Trigger.RUN_COMPLETED)).block();
        Mockito.doReturn(Mono.error(new IllegalStateException("connect to http://10.1.2.3:9000 failed with secret hunter2")))
                .doReturn(Mono.error(StandardErrorCodes.JOB_NOT_FOUND.wrapAsException("job-target")))
                .when(this.jobManager).createRunForJob(any(), anyString(), any());

        this.manager.onRunFinished(this.tenant, PlannedJob.JOB, "job-source", "run-internal", "complete", 0).block();
        this.manager.onRunFinished(this.tenant, PlannedJob.JOB, "job-source", "run-api", "complete", 0).block();

        List<TriggerEvent> events = this.manager.findEvents(this.tenant, created.getId()).collectList().block();
        assertThat(events).hasSize(2).allSatisfy(e -> assertThat(e.status()).isEqualTo(TriggerEvent.FAILED));
        assertThat(events).filteredOn(e -> e.eventKey().equals("run:run-internal")).singleElement()
                .satisfies(e -> assertThat(e.detail()).isEqualTo("The launch failed for a reason internal to the platform"));
        assertThat(events).filteredOn(e -> e.eventKey().equals("run:run-api")).singleElement()
                .satisfies(e -> assertThat(e.detail()).contains("JOB_NOT_FOUND", "job-target"));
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

    private static StoredObject object(String key) {
        return new StoredObject(key, "\"e\"", 1L, NOW);
    }

    /** Written after {@code NOW}, the instant of the baselines of these tests. */
    private static StoredObject writtenSince(String key) {
        return new StoredObject(key, "\"e\"", 1L, NOW.plusSeconds(60));
    }

    private static List<StoredObject> objects(int count) {
        return java.util.stream.IntStream.range(0, count).mapToObj(i -> object("incoming/%05d.csv".formatted(i))).toList();
    }

    private Trigger fileTrigger() {
        return this.manager.createTrigger(this.tenant, "p-1", request(Trigger.OBJECT_CREATED)).block();
    }

    private void scan() {
        this.manager.scanObjects(NOW).collectList().block(Duration.ofSeconds(60));
    }

    private List<TriggerEvent> events(Trigger trigger) {
        return this.manager.findEvents(this.tenant, trigger.getId()).collectList().block();
    }

    /** The tests of this class share one database, and the sensor reads every tenant. */
    @org.junit.jupiter.api.AfterEach
    void stopTheTriggers() {
        db.newDatabaseClient().sql("update s_system.run_trigger set enabled = false").then().block();
    }

    @Test
    @DisplayName("a round with 2,500 known objects and nothing new costs a handful of statements, not one per object")
    void aQuietRoundIsCheap() {
        fileTrigger();
        this.objects.set(objects(2500));
        scan();
        Mockito.clearInvocations(this.databaseClient);

        scan();

        // The triggers, one lookup per batch of 1,000 keys (3), and the removal of a past failure.
        assertThat(Mockito.mockingDetails(this.databaseClient).getInvocations().stream()
                .filter(i -> i.getMethod().getName().equals("sql")).count()).isEqualTo(5);
        assertThat(this.lances).isEmpty();
    }

    @Test
    @DisplayName("two replicas that see the same new file at the same time launch ONE run")
    void twoReplicasOneRun() {
        fileTrigger();
        scan();
        this.objects.set(objects(20));

        TriggerManager other = this.managerWithLimit.apply(100_000);
        Flux.merge(this.manager.scanObjects(NOW).subscribeOn(Schedulers.parallel()), other.scanObjects(NOW).subscribeOn(Schedulers.parallel()))
                .blockLast(Duration.ofSeconds(30));

        assertThat(this.lances).hasSize(20);
    }

    @Test
    @DisplayName("past the scan limit: the files read are treated, and ONE row says so, until the files fit again")
    void theScanLimitIsSaid() {
        this.manager = this.managerWithLimit.apply(3);
        Trigger created = fileTrigger();
        this.objects.set(objects(1));
        scan();
        this.objects.set(objects(3));
        scan();
        assertThat(events(created)).as("at the limit, nothing is cut").allMatch(e -> e.status().equals(TriggerEvent.FIRED)).hasSize(2);

        this.objects.set(objects(5));
        scan();
        this.clock.set(NOW.plusSeconds(30));
        scan();

        assertThat(this.lances).as("the fourth and fifth are beyond the limit").hasSize(2);
        assertThat(events(created)).filteredOn(e -> e.eventKey().startsWith(TriggerEvent.SENSOR_PREFIX)).singleElement()
                .satisfies(e -> {
                    assertThat(e.eventKey()).isEqualTo("sensor:scan-limit");
                    assertThat(e.status()).isEqualTo(TriggerEvent.FAILED);
                    assertThat(e.detail()).contains("first 3 files");
                    assertThat(e.created()).as("the last time it was seen").isEqualTo(NOW.plusSeconds(30));
                });

        this.objects.set(objects(3));
        scan();
        assertThat(events(created)).noneMatch(e -> e.eventKey().startsWith(TriggerEvent.SENSOR_PREFIX)).hasSize(2);
    }

    @Test
    @DisplayName("a failing sensor: ONE row per cause, replaced by another cause, removed when it works; no address of the platform in it")
    void aFailingSensorSaysSoOnce() {
        Trigger created = fileTrigger();
        scan();

        this.listingFails.set(StandardErrorCodes.BUCKET_STORAGE_REFUSED.wrapAsException("AccessDenied (HTTP 403)"));
        scan();
        scan();
        assertThat(events(created)).singleElement().satisfies(e -> {
            assertThat(e.eventKey()).isEqualTo("sensor:BUCKET_STORAGE_REFUSED");
            assertThat(e.detail()).contains("AccessDenied (HTTP 403)");
        });

        this.listingFails.set(new IllegalStateException("connect to http://10.1.2.3:9000 failed with secret hunter2"));
        scan();
        assertThat(events(created)).singleElement().satisfies(e -> {
            assertThat(e.eventKey()).isEqualTo("sensor:error");
            assertThat(e.detail()).doesNotContain("10.1.2.3").doesNotContain("hunter2");
        });

        this.listingFails.set(new FeatureDisabledException("bucket.gcp"));
        scan();
        assertThat(events(created)).singleElement().satisfies(e -> assertThat(e.eventKey()).isEqualTo("sensor:unsupported"));

        this.listingFails.set(null);
        scan();
        assertThat(events(created)).isEmpty();

        Mockito.when(this.bucketManager.findBucketByBucketId(any(), Mockito.eq("bucket-1"))).thenReturn(Mono.empty());
        scan();
        assertThat(events(created)).singleElement().satisfies(e -> assertThat(e.detail()).contains("no longer exists"));
    }

    @Test
    @DisplayName("more enabled triggers than one page of 200: every one is read")
    void everyTriggerIsRead() {
        Trigger first = fileTrigger();
        for (int i = 0; i < TriggerManager.TRIGGER_PAGE; i++) {
            Trigger copy = this.repository.find(this.tenant, first.getId()).block();
            copy.setId(UUID.randomUUID().toString());
            this.repository.create(this.tenant, copy, null).block();
        }

        scan();

        assertThat(this.repository.findByProject(this.tenant, "p-1").collectList().block())
                .hasSize(TriggerManager.TRIGGER_PAGE + 1).allMatch(Trigger::isBaselined);
    }

    /** A trigger as the released sensor left it: baselined on the first page of the listing, nothing further. */
    private Trigger releasedTrigger(List<StoredObject> firstPage) {
        Trigger created = fileTrigger();
        this.repository.rememberAll(this.tenant.getId(), created.getId(), firstPage.stream().map(TriggerManager::key).toList(),
                TriggerEvent.BASELINE, NOW).block();
        db.newDatabaseClient().sql("update s_system.run_trigger set baselined = true where id = :id").bind("id", created.getId()).then().block();
        return created;
    }

    private Trigger stored(Trigger trigger) {
        return this.repository.find(this.tenant, trigger.getId()).block();
    }

    @Test
    @DisplayName("UPGRADE: a baseline of the first page only; the files after it start nothing, even recent, the one that arrived within it starts one run")
    void upgradeStartsNothingForFilesNeverRead() {
        List<StoredObject> before = objects(1499);
        Trigger released = releasedTrigger(before.subList(0, 1000));
        List<StoredObject> now = new java.util.ArrayList<>(before);
        now.add(501, writtenSince("incoming/00500-new.csv"));
        now.add(writtenSince("incoming/01499-never-read.csv"));
        this.objects.set(now);

        scan();

        assertThat(this.lances).hasSize(1);
        assertThat(TriggerContext.event(this.lances.getFirst()).orElseThrow()).contains("incoming/00500-new.csv");
        assertThat(stored(released).isBaselinedAll()).isTrue();

        now.add(object("incoming/zz-later.csv"));
        scan();
        assertThat(this.lances).as("after the upgrade, a name at the end is a new file").hasSize(2);
    }

    @Test
    @DisplayName("UPGRADE: folder markers had shortened the first page; the old files behind them start nothing, one written since starts its run")
    void upgradeAfterAPageShortenedByFolderMarkers() {
        // The storage gave 1,000 names, 50 of them markers ("dir/") that no listing shows: 950 files were seen.
        List<StoredObject> now = new java.util.ArrayList<>(objects(2000));
        Trigger released = releasedTrigger(now.subList(0, 950));
        now.add(960, writtenSince("incoming/00959-new.csv"));
        this.objects.set(now);
        // A later round of that sensor launched a run: the date that counts is still the one of the baseline.
        this.repository.remember(new TriggerEvent(released.getId(), "object:incoming/deleted-since.csv@e", this.tenant.getId(),
                TriggerEvent.FIRED, "run-1", null, NOW.plusSeconds(1800))).block();
        // Suspended for the time of the upgrade, and enabled again after the file arrived.
        db.newDatabaseClient().sql("update s_system.run_trigger set updated = :later where id = :id")
                .bind("later", NOW.plusSeconds(3600).atOffset(java.time.ZoneOffset.UTC)).bind("id", released.getId()).then().block();

        scan();

        assertThat(this.lances).singleElement()
                .satisfies(r -> assertThat(TriggerContext.event(r).orElseThrow()).contains("incoming/00959-new.csv"));
    }

    @Test
    @DisplayName("UPGRADE: a trigger moved to another prefix took a second baseline; a file written between the two starts nothing")
    void upgradeAfterASecondBaseline() {
        Trigger released = releasedTrigger(List.of(object("former-prefix/a.csv")));
        this.repository.rememberAll(this.tenant.getId(), released.getId(), List.of(TriggerManager.key(object("incoming/00000.csv"))),
                TriggerEvent.BASELINE, NOW.plusSeconds(120)).block();
        this.objects.set(List.of(object("incoming/00000.csv"), writtenSince("incoming/00001-between.csv"),
                new StoredObject("incoming/00002-after.csv", "\"e\"", 1L, NOW.plusSeconds(180))));

        scan();

        assertThat(this.lances).singleElement()
                .satisfies(r -> assertThat(TriggerContext.event(r).orElseThrow()).contains("incoming/00002-after.csv"));
    }

    @Test
    @DisplayName("UPGRADE: a baseline that found no file; the first one to arrive starts its run")
    void upgradeOfAnEmptyBaseline() {
        releasedTrigger(List.of());
        this.objects.set(List.of(writtenSince("incoming/first.csv"), new StoredObject("incoming/undated.csv", null, null, null)));

        scan();

        assertThat(this.lances).as("a storage that gives no date: nothing says the file is old").hasSize(2);
    }

    @Test
    @DisplayName("a trigger suspended while its round starts runs starts no other; enabled again, it goes on with the files left")
    void suspendingStopsTheRound() {
        Trigger created = fileTrigger();
        scan();
        this.objects.set(objects(30));
        AtomicReference<Boolean> suspend = new AtomicReference<>(true);
        Mockito.doAnswer(inv -> {
            JobRun run = inv.getArgument(2);
            run.setId("run-" + UUID.randomUUID());
            this.lances.add(run);
            return (suspend.get() ? enable(created, false) : Mono.empty()).thenReturn(run);
        }).when(this.jobManager).createRunForJob(any(), anyString(), any());

        scan();
        assertThat(this.lances).as("the one that was starting").hasSize(1);
        assertThat(events(created)).as("nothing to report").singleElement().satisfies(e -> assertThat(e.status()).isEqualTo(TriggerEvent.FIRED));

        suspend.set(false);
        enable(created, true).block();
        scan();
        assertThat(this.lances).hasSize(30);
    }

    private Mono<Void> enable(Trigger trigger, boolean enabled) {
        return db.newDatabaseClient().sql("update s_system.run_trigger set enabled = :enabled where id = :id")
                .bind("enabled", enabled).bind("id", trigger.getId()).then();
    }

    @Test
    @DisplayName("a trigger edited while its round starts runs: the files left go to the new target, at the next round")
    void anEditEndsTheRound() {
        Trigger created = fileTrigger();
        scan();
        this.objects.set(objects(10));
        List<String> targets = new CopyOnWriteArrayList<>();
        Mockito.doAnswer(inv -> {
            JobRun run = inv.getArgument(2);
            run.setId("run-" + UUID.randomUUID());
            targets.add(inv.getArgument(1));
            if (targets.size() > 1) {
                return Mono.just(run);
            }
            this.clock.set(NOW.plusSeconds(5));
            return Mono.zip(this.repository.find(this.tenant, created.getId()), this.repository.find(this.tenant, created.getId()))
                    .flatMap(t -> {
                        t.getT2().setTargetId("job-other");
                        return this.manager.updateTrigger(this.tenant, t.getT1(), t.getT2());
                    })
                    .thenReturn(run);
        }).when(this.jobManager).createRunForJob(any(), anyString(), any());

        scan();
        assertThat(targets).containsExactly("job-target");

        scan();
        assertThat(targets).hasSize(10).filteredOn("job-other"::equals).hasSize(9);
    }

    @Test
    @DisplayName("a burst: one round starts a bounded number of runs for one trigger, the next rounds the rest")
    void aBurstIsSpreadOverTheRounds() {
        this.manager.setLaunchesPerRound(10);
        Trigger created = fileTrigger();
        scan();
        this.objects.set(objects(25));

        scan();
        assertThat(this.lances).hasSize(10);
        assertThat(events(created)).as("nothing to report").allMatch(e -> e.status().equals(TriggerEvent.FIRED));

        scan();
        scan();
        assertThat(this.lances).hasSize(25);
    }

    @Test
    @DisplayName("a listing that fails half-way: what was launched stays launched, the upgrade and the baseline are not marked")
    void aListingThatFailsHalfWay() {
        List<StoredObject> before = objects(2500);
        Trigger released = releasedTrigger(before.subList(0, 1000));
        Trigger fresh = fileTrigger();
        List<StoredObject> now = new java.util.ArrayList<>(before);
        now.add(1, writtenSince("incoming/00000-new.csv"));
        this.objects.set(now);
        this.listingBreaksAfter.set(1500);

        scan();

        assertThat(this.lances).hasSize(1);
        assertThat(stored(released).isBaselinedAll()).isFalse();
        assertThat(stored(fresh).isBaselined()).isFalse();
        assertThat(events(released)).filteredOn(e -> e.eventKey().startsWith(TriggerEvent.SENSOR_PREFIX)).hasSize(1);

        this.listingBreaksAfter.set(0);
        scan();
        assertThat(this.lances).hasSize(1);
        assertThat(stored(released).isBaselinedAll()).isTrue();
        assertThat(stored(fresh).isBaselined()).isTrue();
    }

    @Test
    @DisplayName("a round that ends after the prefix was edited does not mark the new one as read")
    void anEditDuringARoundKeepsTheNewSourceUnread() {
        Trigger scanned = fileTrigger();
        scan();
        Trigger edited = stored(scanned);
        edited.setPrefix("other/");
        this.manager.updateTrigger(this.tenant, stored(scanned), edited).block();
        assertThat(stored(scanned).isBaselinedAll()).isFalse();

        this.repository.markBaselined(this.tenant.getId(), scanned, NOW).block();

        assertThat(stored(scanned).isBaselined()).isFalse();
    }

    @Test
    @DisplayName("a trigger renamed from a copy read before its baseline keeps the baseline; another bucket or prefix takes a new one")
    void anEditFromAnOldCopyKeepsTheBaseline() {
        Trigger before = fileTrigger();
        scan();
        Trigger renamed = stored(before);
        renamed.setName("renamed");

        assertThat(this.manager.updateTrigger(this.tenant, before, renamed).block()).returns("renamed", Trigger::getName)
                .returns(true, Trigger::isBaselined).returns(true, Trigger::isBaselinedAll);

        Trigger moved = stored(before);
        moved.setSourceId("bucket-2");
        assertThat(this.repository.update(this.tenant, moved).block()).returns(false, Trigger::isBaselined).returns(false, Trigger::isBaselinedAll);
        this.repository.markBaselined(this.tenant.getId(), stored(before), NOW).block();
        Trigger widened = stored(before);
        widened.setPrefix(null);
        assertThat(this.repository.update(this.tenant, widened).block()).returns(false, Trigger::isBaselined).returns(false, Trigger::isBaselinedAll);
    }

    @Test
    @DisplayName("the JSON of a trigger says nothing of the baseline")
    void theBaselineStaysInside() {
        assertThat(tools.jackson.databind.json.JsonMapper.builder()
                .addMixIn(Trigger.class, graal.systems.system.json.TriggerMixin.class).build()
                .writeValueAsString(new Trigger())).doesNotContain("baselined");
    }

    @Test
    @DisplayName("a storage that never answers holds neither the other triggers nor the round: its owner is told")
    void aSilentStorageHoldsNobody() {
        Trigger silent = fileTrigger();
        Trigger other = stored(silent);
        // The sensor reads in id order: the silent one first.
        db.newDatabaseClient().sql("update s_system.run_trigger set id = :first, source_id = 'bucket-silent' where id = :id")
                .bind("first", "0-" + silent.getId()).bind("id", silent.getId()).then().block();
        silent.setId("0-" + silent.getId());
        other.setId("1-" + UUID.randomUUID());
        this.repository.create(this.tenant, other, null).block();
        AtomicReference<Boolean> silentGaveUp = new AtomicReference<>(false);
        List<Boolean> launchedAfterIt = new CopyOnWriteArrayList<>();
        Bucket bucket = new Bucket();
        bucket.setId("bucket-silent");
        Mockito.when(this.bucketManager.findBucketByBucketId(any(), Mockito.eq("bucket-silent"))).thenReturn(Mono.just(bucket));
        Mockito.when(this.bucketManager.listObjects(any(), Mockito.same(bucket), any(), anyInt())).thenAnswer(inv ->
                graal.systems.system.blob.ListingPages.<StoredObject>follow(token -> Mono.never(), o -> null, Duration.ofSeconds(3))
                        .doOnError(e -> silentGaveUp.set(true)));
        this.repository.markBaselined(this.tenant.getId(), other, NOW).block();
        this.objects.set(objects(1));
        Mockito.doAnswer(inv -> {
            launchedAfterIt.add(silentGaveUp.get());
            JobRun run = inv.getArgument(2);
            run.setId("run-" + UUID.randomUUID());
            return Mono.just(run);
        }).when(this.jobManager).createRunForJob(any(), anyString(), any());

        this.manager.scanObjects(NOW).collectList().block(Duration.ofSeconds(30));

        assertThat(launchedAfterIt).containsExactly(false);
        assertThat(events(silent)).singleElement().satisfies(e -> {
            assertThat(e.eventKey()).isEqualTo("sensor:BUCKET_STORAGE_REFUSED");
            assertThat(e.detail()).contains("not answered within 3 seconds");
        });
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
