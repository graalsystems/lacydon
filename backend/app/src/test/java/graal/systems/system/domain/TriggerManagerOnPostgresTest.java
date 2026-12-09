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
 * Les déclencheurs sur événement (registre F3.11, ADR 0046) contre un VRAI PostgreSQL migré par
 * Liquibase (changelog {@code job-updates-1.19-triggers}) et le VRAI coffre des locataires (secret de
 * webhook scellé). Prouvé : la fin d'un run lance la cible, une seule fois même si l'événement arrive
 * deux fois en même temps ; l'arrivée d'un fichier lance la cible, pas les fichiers d'avant ; un appel
 * signé lance la cible, un appel mal signé, périmé ou rejoué non ; le droit avant tout.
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
    /** Les portées accordées à l'appelant, comme « type/id/action ». */
    private final Set<String> granted = new CopyOnWriteArraySet<>();
    private final List<JobRun> lances = new CopyOnWriteArrayList<>();
    private final AtomicReference<List<StoredObject>> objets = new AtomicReference<>(List.of());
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
            if (id.equals("job-inconnu")) {
                return Mono.empty();
            }
            Job job = new Job();
            job.setId(id);
            job.setProjectId(id.equals("job-ailleurs") ? "p-2" : "p-1");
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
        Mockito.when(this.bucketManager.listObjects(any(), any(), any(), anyInt())).thenAnswer(inv -> Flux.fromIterable(this.objets.get()));
        this.manager = new TriggerManager(this.repository, projects, jobs, Mockito.mock(WorkflowRepositoryAdapter.class), buckets,
                tenants, this.jobManager, Mockito.mock(WorkflowManagerInputPort.class), this.bucketManager, this.rbac,
                new EncryptedMetadataTenantSecretStore("0123456789abcdef0123456789abcdef"), this.clock::get,
                Duration.ofMinutes(5), 1000, "http://localhost:8089");
        this.manager.setPublicUrl("https://app.graal.test/");
        // Par défaut : l'appelant peut lancer dans p-1, lire le job source et le bucket.
        this.granted.addAll(List.of("project/p-1/" + "/run/create", "job/job-source/" + "/job/read", "bucket/bucket-1/" + "/bucket/read"));
    }

    private Trigger request(String type) {
        Trigger t = new Trigger();
        t.setName("t-" + type);
        t.setType(type);
        t.setTargetKind(PlannedJob.JOB);
        t.setTargetId("job-cible");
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
    @DisplayName("FIN D'UN RUN : la cible est lancée sous l'identité système, avec l'événement ; deux livraisons simultanées → UN run")
    void finDeRun() {
        Trigger created = this.manager.createTrigger(this.tenant, "p-1", request(Trigger.RUN_COMPLETED)).block();
        assertThat(created.getInfrastructureId()).as("celle du cron de la cible").isEqualTo("infra-cron");
        assertThat(created.getStatuses()).containsExactly("complete");
        assertThat(created.getSecret()).isNull();

        this.manager.onRunFinished(this.tenant, PlannedJob.JOB, "job-source", "run-src-1", "failed", 0).block();
        assertThat(this.lances).as("statut non écouté").isEmpty();

        Flux.merge(this.manager.onRunFinished(this.tenant, PlannedJob.JOB, "job-source", "run-src-2", "complete", 0).subscribeOn(Schedulers.parallel()),
                this.manager.onRunFinished(this.tenant, PlannedJob.JOB, "job-source", "run-src-2", "complete", 0).subscribeOn(Schedulers.parallel()))
                .blockLast(Duration.ofSeconds(10));
        assertThat(this.lances).hasSize(1);
        JobRun run = this.lances.getFirst();
        assertThat(run.getJobId()).isEqualTo("job-cible");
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
    @DisplayName("une chaîne de déclencheurs s'arrête à 10 maillons ; un run ne déclenche jamais sa propre cible")
    void chaineBornee() {
        Trigger created = this.manager.createTrigger(this.tenant, "p-1", request(Trigger.RUN_COMPLETED)).block();
        this.manager.onRunFinished(this.tenant, PlannedJob.JOB, "job-source", "run-profond", "complete", TriggerManager.MAX_DEPTH).block();
        assertThat(this.lances).isEmpty();
        assertThat(this.manager.findEvents(this.tenant, created.getId()).blockFirst().status()).isEqualTo(TriggerEvent.FAILED);

        Trigger boucle = request(Trigger.RUN_COMPLETED);
        boucle.setSourceId("job-cible");
        this.granted.add("job/job-cible/" + "/job/read");
        assertThatThrownBy(() -> this.manager.createTrigger(this.tenant, "p-1", boucle).block()).hasMessageContaining("TRIGGER_INVALID");
    }

    @Test
    @DisplayName("ARRIVÉE D'UN FICHIER : les objets présents à la création ne lancent rien ; un nouvel objet lance UNE fois ; réécrit (nouvel ETag), il relance")
    void arriveeDeFichier() {
        Trigger created = this.manager.createTrigger(this.tenant, "p-1", request(Trigger.OBJECT_CREATED)).block();
        this.objets.set(List.of(new StoredObject("incoming/ancien.csv", "\"e1\"", 10L, NOW.minusSeconds(3600))));
        assertThat(this.manager.scanObjects(NOW).collectList().block()).as("ligne de base").isEmpty();
        assertThat(this.lances).isEmpty();

        this.objets.set(List.of(new StoredObject("incoming/ancien.csv", "\"e1\"", 10L, NOW.minusSeconds(3600)),
                new StoredObject("incoming/conso-2026-10-10.csv", "\"e2\"", 42L, NOW)));
        assertThat(this.manager.scanObjects(NOW).collectList().block()).hasSize(1);
        assertThat(this.manager.scanObjects(NOW).collectList().block()).as("déjà vu").isEmpty();
        assertThat(this.lances).hasSize(1);
        assertThat(TriggerContext.event(this.lances.getFirst()).orElseThrow())
                .contains("\"key\":\"incoming/conso-2026-10-10.csv\"").contains("\"bucket_id\":\"bucket-1\"").contains("\"size\":42");

        this.objets.set(List.of(new StoredObject("incoming/conso-2026-10-10.csv", "\"e3\"", 43L, NOW)));
        assertThat(this.manager.scanObjects(NOW).collectList().block()).as("réécrit").hasSize(1);
        assertThat(this.lances).hasSize(2);
        Mockito.verify(this.bucketManager, Mockito.atLeastOnce()).listObjects(any(), any(), Mockito.eq("incoming/"), anyInt());
    }

    @Test
    @DisplayName("WEBHOOK : signé → lancé (202) ; mal signé, périmé, autre déclencheur → le MÊME refus ; rejoué → rien (duplicate) ; secret scellé en base, rotation")
    void webhook() throws Exception {
        Trigger created = this.manager.createTrigger(this.tenant, "p-1", request(Trigger.WEBHOOK)).block();
        String secret = created.getSecret();
        assertThat(secret).hasSize(64);
        assertThat(created.getHookUrl()).as("l'URL PUBLIQUE, pas l'adresse interne")
                .isEqualTo("https://app.graal.test/api/v1/triggers/" + created.getId() + "/hooks");
        assertThat(this.repository.sealedSecret(this.tenant.getId(), created.getId()).block()).as("scellé en base")
                .startsWith("enc:v2:").doesNotContain(secret);
        assertThat(this.manager.findTrigger(this.tenant, created.getId()).block().getSecret()).as("jamais relu").isNull();

        byte[] body = "{\"commit\":\"abc123\"}".getBytes(StandardCharsets.UTF_8);
        String ts = String.valueOf(NOW.getEpochSecond());
        String ok = TriggerManager.sign(secret, ts, body);

        TriggerEvent fired = this.manager.hook(created.getId(), ts, ok, "livraison-1", body).block();
        assertThat(fired.status()).isEqualTo(TriggerEvent.FIRED);
        assertThat(TriggerContext.event(this.lances.getFirst()).orElseThrow()).contains("\"commit\":\"abc123\"");
        assertThat(this.manager.hook(created.getId(), ts, ok, "livraison-1", body).block().status()).isEqualTo(TriggerEvent.DUPLICATE);
        assertThat(this.lances).hasSize(1);

        String old = String.valueOf(NOW.minusSeconds(600).getEpochSecond());
        for (Runnable refus : List.<Runnable>of(
                () -> this.manager.hook(created.getId(), ts, TriggerManager.sign("autre", ts, body), null, body).block(),
                () -> this.manager.hook(created.getId(), old, TriggerManager.sign(secret, old, body), null, body).block(),
                () -> this.manager.hook(created.getId(), ts, ok, null, "{\"commit\":\"x\"}".getBytes(StandardCharsets.UTF_8)).block(),
                () -> this.manager.hook("inconnu", ts, ok, null, body).block(),
                () -> this.manager.hook(created.getId(), "pas-un-nombre", ok, null, body).block())) {
            assertThatThrownBy(refus::run).hasMessageContaining("TRIGGER_SIGNATURE_INVALID");
        }
        assertThat(this.lances).hasSize(1);

        Trigger rotated = this.manager.rotateSecret(this.tenant, created.getId()).block();
        assertThat(rotated.getSecret()).isNotEqualTo(secret);
        assertThatThrownBy(() -> this.manager.hook(created.getId(), ts, ok, "livraison-2", body).block())
                .as("l'ancien secret est refusé aussitôt").hasMessageContaining("TRIGGER_SIGNATURE_INVALID");
        assertThat(this.manager.hook(created.getId(), ts, TriggerManager.sign(rotated.getSecret(), ts, body), "livraison-2", body).block().status())
                .isEqualTo(TriggerEvent.FIRED);
    }

    @Test
    @DisplayName("DROITS : sans /run/create sur le projet ni la cible → refus AVANT validation ; source illisible → 400 ; cible d'un autre projet → 400 ; un déclencheur coupé ne lance rien")
    void droits() {
        this.granted.clear();
        Trigger invalide = request(Trigger.RUN_COMPLETED);
        invalide.setType("n-importe-quoi");
        assertThatThrownBy(() -> this.manager.createTrigger(this.tenant, "p-1", invalide).block()).hasMessageContaining("UNAUTHORIZED");

        this.granted.add("project/p-1/" + "/run/create");
        assertThatThrownBy(() -> this.manager.createTrigger(this.tenant, "p-1", request(Trigger.RUN_COMPLETED)).block())
                .as("la source n'est pas lisible par l'appelant").hasMessageContaining("TRIGGER_INVALID");
        assertThatThrownBy(() -> this.manager.createTrigger(this.tenant, "p-1", request(Trigger.OBJECT_CREATED)).block())
                .as("le bucket n'est pas lisible").hasMessageContaining("TRIGGER_INVALID");
        Trigger ailleurs = request(Trigger.WEBHOOK);
        ailleurs.setTargetId("job-ailleurs");
        assertThatThrownBy(() -> this.manager.createTrigger(this.tenant, "p-1", ailleurs).block()).hasMessageContaining("TRIGGER_INVALID");
        assertThatThrownBy(() -> this.manager.createTrigger(this.tenant, "p-x", request(Trigger.WEBHOOK)).block()).hasMessageContaining("PROJECT_NOT_FOUND");

        this.granted.add("job/job-source/" + "/job/read");
        Trigger t = this.manager.createTrigger(this.tenant, "p-1", request(Trigger.RUN_COMPLETED)).block();
        Trigger coupe = this.repository.find(this.tenant, t.getId()).block();
        coupe.setEnabled(false);
        this.manager.updateTrigger(this.tenant, this.repository.find(this.tenant, t.getId()).block(), coupe).block();
        this.manager.onRunFinished(this.tenant, PlannedJob.JOB, "job-source", "run-x", "complete", 0).block();
        assertThat(this.lances).isEmpty();

        Tenant autre = new Tenant();
        autre.setId("autre");
        assertThat(this.manager.findTrigger(autre, t.getId()).block()).as("autre locataire").isNull();
        this.granted.clear();
        assertThat(this.manager.findTrigger(this.tenant, t.getId()).block()).as("sans droit de lecture : absent").isNull();
    }
}
