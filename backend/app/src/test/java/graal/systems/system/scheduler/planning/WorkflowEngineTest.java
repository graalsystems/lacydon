// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.scheduler.planning;

import graal.systems.core.Tenant;
import graal.systems.jdbc.cluster.LeaderElection;
import graal.systems.jdbc.cluster.LocalReplicaBus;
import graal.systems.system.Event;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.JobTask;
import graal.systems.system.RunAttempt;
import graal.systems.system.RunningWorkflowRun;
import graal.systems.system.Workflow;
import graal.systems.system.WorkflowRun;
import graal.systems.system.WorkflowRunStep;
import graal.systems.system.adapter.TenantRegistryAdapter;
import graal.systems.system.adapter.WorkflowRepositoryAdapter;
import graal.systems.system.port.EventManagerInputPort;
import graal.systems.system.port.JobManagerInputPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static graal.systems.system.domain.WorkflowDagTest.job;
import static graal.systems.system.domain.WorkflowDagTest.workflow;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;

/**
 * Le moteur des workflows EN BASE (2026-10-10, registre F3.7/F3.9), contre un magasin en mémoire aux
 * garanties de la table ({@link InMemoryWorkflowRunSteps}) et un gestionnaire de jobs simulé. Les
 * propriétés prouvées : l'ordre des étapes dépendantes, l'arrêt de la suite sur échec, la reprise par
 * étape, la REPRISE après redémarrage (un nouveau moteur sur la même base continue sans rien relancer),
 * et UNE seule exécution quand deux moteurs tiquent en même temps sur la même base.
 */
class WorkflowEngineTest {

    private static final Instant T0 = Instant.parse("2026-10-10T08:00:00Z");

    private final AtomicReference<Instant> clock = new AtomicReference<>(T0);
    private final InMemoryWorkflowRunSteps store = new InMemoryWorkflowRunSteps();
    private final Tenant tenant = new Tenant();
    private JobManagerInputPort jobs;
    private WorkflowRepositoryAdapter workflows;
    private TenantRegistryAdapter tenants;
    private EventManagerInputPort events;
    /** jobRunId → statut que rend la lecture du run (le RunEventWatcher, en vrai). */
    private final Map<String, String> statuts = new ConcurrentHashMap<>();
    /** Les runs de job créés, dans l'ordre. */
    private final List<JobRun> lances = new CopyOnWriteArrayList<>();
    private final List<Event> emis = new CopyOnWriteArrayList<>();
    private final AtomicInteger sequence = new AtomicInteger();
    private Workflow workflow;
    private WorkflowRun run;

    @BeforeEach
    void before() {
        this.tenant.setId("energie-demo");
        this.jobs = Mockito.mock(JobManagerInputPort.class);
        this.workflows = Mockito.mock(WorkflowRepositoryAdapter.class);
        this.tenants = Mockito.mock(TenantRegistryAdapter.class);
        this.events = Mockito.mock(EventManagerInputPort.class);
        Mockito.when(this.tenants.findTenantById("energie-demo")).thenReturn(Mono.just(this.tenant));
        Mockito.when(this.jobs.createRunForJob(any(), anyString(), any())).thenAnswer(inv -> {
            JobRun created = inv.getArgument(2);
            created.setId(inv.<String>getArgument(1) + "-run-" + this.sequence.incrementAndGet());
            created.setJobId(inv.getArgument(1));
            created.setStatus("running");
            this.lances.add(created);
            return Mono.just(created);
        });
        // Les jobs du projet du workflow, sauf « job-ailleurs », qui vit dans un autre projet.
        Mockito.when(this.jobs.findJobByJobId(any(), anyString())).thenAnswer(inv -> {
            Job job = new Job();
            job.setId(inv.getArgument(1));
            job.setProjectId("job-ailleurs".equals(inv.getArgument(1)) ? "projet-q" : "projet-1");
            return Mono.just(job);
        });
        Mockito.when(this.jobs.findRunByJobIdAndRunId(any(), anyString(), anyString())).thenAnswer(inv -> {
            JobRun found = new JobRun();
            found.setId(inv.getArgument(2));
            found.setStatus(this.statuts.getOrDefault((String) inv.getArgument(2), "running"));
            return Mono.just(found);
        });
        Mockito.when(this.jobs.updateRun(any(), any(Job.class), any(), any())).thenAnswer(inv -> {
            JobRun next = inv.getArgument(3);
            this.statuts.put(next.getId(), next.getStatus());
            return Mono.just(next);
        });
        Mockito.when(this.events.createEventForObjectTypeAndId(any(), any())).thenAnswer(inv -> {
            this.emis.add(inv.getArgument(1));
            return Mono.just(inv.getArgument(1));
        });
    }

    private WorkflowEngine engine() {
        return new WorkflowEngine(this.store, this.workflows, this.tenants, this.jobs, this.events, LeaderElection.ALWAYS,
                new LocalReplicaBus(), this.clock::get, true, Duration.ofSeconds(5), Duration.ofHours(24),
                Duration.ofMinutes(2), 50, "http://localhost:8089");
    }

    private void given(Workflow wf) {
        this.workflow = wf;
        wf.setId("wf-1");
        wf.setProjectId("projet-1");
        this.run = new WorkflowRun();
        this.run.setId("wr-1");
        this.run.setWorkflowId("wf-1");
        this.run.setName("wf");
        this.run.setInfrastructureId("infra-1");
        this.run.setProjectId("projet-1");
        this.run.setStatus("running");
        this.run.setCreated(T0);
        Mockito.when(this.workflows.findWorkflowById(any(), Mockito.eq("wf-1"))).thenReturn(Mono.just(wf));
        Mockito.when(this.workflows.findRunByWorkflowIdAndRunId(any(), Mockito.eq("wf-1"), Mockito.eq("wr-1"))).thenReturn(Mono.just(this.run));
        this.store.accept(new RunningWorkflowRun("energie-demo", "wf-1", "wr-1", "infra-1", T0));
    }

    private void tick(WorkflowEngine engine) {
        engine.tick(this.clock.get()).block(Duration.ofSeconds(10));
    }

    private void later(Duration duration) {
        this.clock.set(this.clock.get().plus(duration));
    }

    private void finir(String jobId, String status) {
        this.lances.stream().filter(r -> r.getJobId().equals(jobId)).forEach(r -> this.statuts.put(r.getId(), status));
    }

    private List<String> jobsLances() {
        return this.lances.stream().map(JobRun::getJobId).toList();
    }

    private List<String> fins() {
        return this.emis.stream().filter(e -> e.getMetadata().any().get("step") == null).map(Event::getType).toList();
    }

    @Test
    @DisplayName("deux étapes chaînées : b attend la FIN de a, puis le run finit complete, une seule fois")
    void deuxEtapes() {
        given(workflow(job("a"), job("b", "a")));
        WorkflowEngine engine = engine();

        tick(engine);
        assertThat(jobsLances()).containsExactly("job-a");
        tick(engine);
        assertThat(jobsLances()).as("a n'est pas fini : b n'est pas lancé").containsExactly("job-a");

        finir("job-a", "complete");
        tick(engine);
        assertThat(jobsLances()).containsExactly("job-a", "job-b");
        assertThat(this.lances.get(1).getName()).isEqualTo("wf/b");
        assertThat(this.lances.get(1).getInfrastructureId()).isEqualTo("infra-1");
        // 2026-10-26 : le run d'étape porte son workflow ET son run de workflow — dimensions de son usage facturé.
        assertThat(this.lances.get(1).getMetadata().any())
                .containsEntry(WorkflowEngine.META_WORKFLOW, "wf-1")
                .containsEntry(WorkflowEngine.META_WORKFLOW_RUN, "wr-1");
        assertThat(WorkflowEngine.META_WORKFLOW).as("la clé que lit RunUsage (domaine)").isEqualTo("graal.systems/workflow");
        assertThat(WorkflowEngine.META_WORKFLOW_RUN).isEqualTo("graal.systems/workflow-run");

        finir("job-b", "complete");
        tick(engine);
        tick(engine);
        assertThat(this.store.runs.get("wr-1")).isEqualTo("complete");
        assertThat(fins()).containsExactly("started", "complete");
    }

    @Test
    @DisplayName("métriques : un tic mesuré par passage du leader ; étapes launched, succeeded, failed — sans run ni locataire en tag")
    void metriques() {
        given(workflow(job("a"), job("b", "a")));
        WorkflowEngine engine = engine();
        io.micrometer.core.instrument.simple.SimpleMeterRegistry registry = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        engine.setMeterRegistry(registry);

        tick(engine);
        finir("job-a", "complete");
        tick(engine);
        finir("job-b", "failed");
        tick(engine);

        assertThat(registry.get("graal.workflow.ticks").tag("outcome", "ok").timer().count()).isEqualTo(3);
        assertThat(registry.get("graal.workflow.steps").tag("outcome", "launched").counter().count()).isEqualTo(2);
        assertThat(registry.get("graal.workflow.steps").tag("outcome", "succeeded").counter().count()).isEqualTo(1);
        assertThat(registry.get("graal.workflow.steps").tag("outcome", "failed").counter().count()).isEqualTo(1);
        assertThat(registry.getMeters()).allSatisfy(m -> assertThat(m.getId().getTags())
                .extracting(t -> t.getKey()).containsExactly("outcome"));
    }

    @Test
    @DisplayName("un échec ARRÊTE la suite : b n'est jamais lancé, le run finit failed et l'événement failed part (alertes)")
    void echecArreteLaSuite() {
        given(workflow(job("a"), job("b", "a")));
        WorkflowEngine engine = engine();
        tick(engine);
        finir("job-a", "failed");
        tick(engine);
        tick(engine);
        assertThat(jobsLances()).containsExactly("job-a");
        assertThat(this.store.runs.get("wr-1")).isEqualTo("failed");
        assertThat(fins()).containsExactly("started", "failed");
    }

    @Test
    @DisplayName("reprise par étape : a échoue, est relancée APRÈS son délai avec GRAAL_ATTEMPT=2, réussit, puis b")
    void repriseParEtape() {
        JobTask a = job("a");
        a.setRetries(1);
        a.setRetryDelaySeconds(30);
        given(workflow(a, job("b", "a")));
        WorkflowEngine engine = engine();
        tick(engine);
        assertThat(RunAttempt.attempt(this.lances.getFirst())).contains(1);
        assertThat(RunAttempt.workflowRun(this.lances.getFirst())).contains("wr-1");
        finir("job-a", "failed");
        tick(engine);
        assertThat(jobsLances()).as("le délai de reprise n'est pas écoulé").containsExactly("job-a");

        later(Duration.ofSeconds(31));
        tick(engine);
        assertThat(jobsLances()).containsExactly("job-a", "job-a");
        assertThat(RunAttempt.attempt(this.lances.get(1))).contains(2);
        assertThat(this.lances.get(1).getName()).isEqualTo("wf/a#2");

        this.statuts.put(this.lances.get(1).getId(), "complete");
        tick(engine);
        assertThat(jobsLances()).containsExactly("job-a", "job-a", "job-b");
        assertThat(this.store.runs.get("wr-1")).isEqualTo("running");
    }

    @Test
    @DisplayName("reprises épuisées : retries=1 et deux échecs → failed, aucune troisième tentative")
    void reprisesEpuisees() {
        JobTask a = job("a");
        a.setRetries(1);
        a.setRetryDelaySeconds(0);
        given(workflow(a));
        WorkflowEngine engine = engine();
        tick(engine);
        finir("job-a", "failed");
        tick(engine);
        finir("job-a", "failed");
        tick(engine);
        tick(engine);
        assertThat(jobsLances()).containsExactly("job-a", "job-a");
        assertThat(this.store.runs.get("wr-1")).isEqualTo("failed");
    }

    @Test
    @DisplayName("REDÉMARRAGE : un nouveau moteur sur la même base reprend le run — a n'est pas relancée, b part, le run finit complete")
    void repriseApresRedemarrage() {
        given(workflow(job("a"), job("b", "a")));
        WorkflowEngine avant = engine();
        tick(avant);
        assertThat(jobsLances()).containsExactly("job-a");
        avant.stop(); // la réplique meurt ; seule la base reste

        finir("job-a", "complete");
        WorkflowEngine apres = engine();
        tick(apres);
        assertThat(jobsLances()).containsExactly("job-a", "job-b");
        finir("job-b", "complete");
        tick(apres);
        assertThat(this.store.runs.get("wr-1")).isEqualTo("complete");
    }

    @Test
    @DisplayName("DEUX RÉPLIQUES qui se croient toutes deux leader et tiquent en même temps : chaque étape n'est lancée qu'une fois, une seule fin émise")
    void deuxRepliquesUneExecution() {
        given(workflow(job("a"), job("b"), job("c", "a", "b")));
        WorkflowEngine un = engine();
        WorkflowEngine deux = engine();
        for (int i = 0; i < 6; i++) {
            Flux.merge(un.tick(this.clock.get()).subscribeOn(Schedulers.parallel()),
                    deux.tick(this.clock.get()).subscribeOn(Schedulers.parallel())).blockLast(Duration.ofSeconds(10));
            this.lances.forEach(r -> this.statuts.put(r.getId(), "complete"));
        }
        assertThat(jobsLances()).containsExactlyInAnyOrder("job-a", "job-b", "job-c");
        assertThat(this.store.runs.get("wr-1")).isEqualTo("complete");
        assertThat(fins().stream().filter("complete"::equals)).hasSize(1);
    }

    @Test
    @DisplayName("une tentative réservée sans run noté (mort entre réservation et lancement) est perdue après 2 min : comptée en échec, jamais doublée")
    void tentativePerdue() {
        JobTask a = job("a");
        a.setRetries(1);
        a.setRetryDelaySeconds(0);
        given(workflow(a));
        this.store.reserve(new WorkflowRunStep("wr-1", "energie-demo", "a", 1, "job-a", null, WorkflowRunStep.STARTING, null, T0, T0)).block();
        WorkflowEngine engine = engine();
        tick(engine);
        assertThat(jobsLances()).as("moins de 2 min : la tentative peut encore être en cours de lancement").isEmpty();
        later(Duration.ofMinutes(3));
        tick(engine);
        tick(engine);
        assertThat(jobsLances()).as("la tentative 1 est perdue, la 2 part").containsExactly("job-a");
        assertThat(RunAttempt.attempt(this.lances.getFirst())).contains(2);
    }

    @Test
    @DisplayName("une étape vers un job d'un AUTRE projet n'est jamais lancée en système : le run finit failed")
    void jobDUnAutreProjetJamaisLance() {
        given(workflow(job("ailleurs")));
        WorkflowEngine engine = engine();
        tick(engine);
        tick(engine);
        assertThat(jobsLances()).isEmpty();
        assertThat(this.store.runs.get("wr-1")).isEqualTo("failed");
    }

    @Test
    @DisplayName("arrêt : les étapes EN COURS sont tuées, et un run qui n'est plus running n'avance plus")
    void arret() {
        given(workflow(job("a"), job("b")));
        WorkflowEngine engine = engine();
        tick(engine);
        assertThat(jobsLances()).containsExactlyInAnyOrder("job-a", "job-b");
        engine.stop(this.tenant, "wr-1").block();
        assertThat(this.statuts.values()).containsOnly("killed");
        assertThat(this.store.steps.values()).extracting(WorkflowRunStep::status).as("les étapes tuées ne restent pas running")
                .containsOnly(WorkflowRunStep.FAILED);
        this.store.runs.put("wr-1", "killed");
        tick(engine);
        assertThat(jobsLances()).hasSize(2);
    }

    @Test
    @DisplayName("une réplique qui n'est pas leader ne fait rien")
    void pasLeader() {
        given(workflow(job("a")));
        LeaderElection jamais = new LeaderElection() {
            @Override
            public boolean isLeader() {
                return false;
            }

            @Override
            public Flux<Boolean> leadership() {
                return Flux.just(false);
            }
        };
        WorkflowEngine engine = new WorkflowEngine(this.store, this.workflows, this.tenants, this.jobs, this.events, jamais,
                new LocalReplicaBus(), this.clock::get, true, Duration.ofSeconds(5), Duration.ofHours(24),
                Duration.ofMinutes(2), 50, "http://localhost:8089");
        tick(engine);
        assertThat(jobsLances()).isEmpty();
    }

    @Test
    @DisplayName("délai du workflow dépassé : les étapes en cours sont tuées et le run finit failed")
    void delaiDepasse() {
        given(workflow(job("a")));
        WorkflowEngine engine = engine();
        tick(engine);
        later(Duration.ofHours(25));
        tick(engine);
        assertThat(this.store.runs.get("wr-1")).isEqualTo("failed");
        assertThat(this.statuts.values()).containsOnly("killed");
    }

    // ---- Lot L2 (2026-10-21) : sémantique des workflows ----

    private static JobTask rule(JobTask task, String rule) {
        task.setTriggerRule(rule);
        return task;
    }

    private WorkflowRunStep step(String name) {
        return this.store.steps.values().stream().filter(x -> x.taskName().equals(name))
                .max(java.util.Comparator.comparingInt(WorkflowRunStep::attempt)).orElse(null);
    }

    @Test
    @DisplayName("all_done : la tâche de nettoyage tourne APRÈS un échec, et le run finit failed même si elle réussit")
    void allDoneApresEchec() {
        given(workflow(job("a"), rule(job("nettoyage", "a"), "all_done")));
        WorkflowEngine engine = engine();
        tick(engine);
        finir("job-a", "failed");
        tick(engine);
        assertThat(jobsLances()).as("nettoyage est lancé malgré l'échec de a").containsExactly("job-a", "job-nettoyage");
        finir("job-nettoyage", "complete");
        tick(engine);
        tick(engine);
        assertThat(step("nettoyage").status()).isEqualTo(WorkflowRunStep.SUCCEEDED);
        assertThat(this.store.runs.get("wr-1")).as("une étape a échoué : le run est en échec").isEqualTo("failed");
        assertThat(fins()).containsExactly("started", "failed");
    }

    @Test
    @DisplayName("all_done : lancée aussi quand tout réussit, et le run finit complete")
    void allDoneQuandToutReussit() {
        given(workflow(job("a"), rule(job("nettoyage", "a"), "all_done")));
        WorkflowEngine engine = engine();
        tick(engine);
        finir("job-a", "complete");
        tick(engine);
        finir("job-nettoyage", "complete");
        tick(engine);
        tick(engine);
        assertThat(jobsLances()).containsExactly("job-a", "job-nettoyage");
        assertThat(this.store.runs.get("wr-1")).isEqualTo("complete");
    }

    @Test
    @DisplayName("one_failed : l'alerte ne part que si une dépendance a échoué ; sinon elle est sautée")
    void oneFailed() {
        given(workflow(job("a"), rule(job("alerte", "a"), "one_failed")));
        WorkflowEngine engine = engine();
        tick(engine);
        finir("job-a", "failed");
        tick(engine);
        assertThat(jobsLances()).containsExactly("job-a", "job-alerte");
        finir("job-alerte", "complete");
        tick(engine);
        tick(engine);
        assertThat(this.store.runs.get("wr-1")).isEqualTo("failed");
    }

    @Test
    @DisplayName("one_failed : sautée quand tout réussit, le run finit complete")
    void oneFailedSauteeQuandToutReussit() {
        given(workflow(job("a"), rule(job("alerte", "a"), "one_failed")));
        WorkflowEngine engine = engine();
        tick(engine);
        finir("job-a", "complete");
        tick(engine);
        tick(engine);
        assertThat(jobsLances()).containsExactly("job-a");
        assertThat(step("alerte").status()).isEqualTo(WorkflowRunStep.SKIPPED);
        assertThat(this.store.runs.get("wr-1")).isEqualTo("complete");
    }

    @Test
    @DisplayName("all_success (défaut) dans un graphe qui a une règle : la suite d'un échec est sautée, pas lancée")
    void allSuccessSauteeApresEchec() {
        given(workflow(job("a"), job("b", "a"), rule(job("nettoyage", "b"), "all_done")));
        WorkflowEngine engine = engine();
        tick(engine);
        finir("job-a", "failed");
        tick(engine);
        assertThat(step("b").status()).isEqualTo(WorkflowRunStep.SKIPPED);
        assertThat(jobsLances()).as("b jamais lancé, nettoyage lancé dans le même tic").containsExactly("job-a", "job-nettoyage");
        finir("job-nettoyage", "complete");
        tick(engine);
        tick(engine);
        assertThat(this.store.runs.get("wr-1")).isEqualTo("failed");
    }

    // ---- failure_policy (2026-12-11) ----

    private static Workflow downstream(Workflow wf) {
        wf.setFailurePolicy(Workflow.FAILURE_POLICY_DOWNSTREAM);
        return wf;
    }

    @Test
    @DisplayName("failure_policy=stop (défaut) : un échec sur une branche empêche l'autre branche de continuer")
    void stopArreteLesBranchesIndependantes() {
        given(workflow(job("a"), job("b"), job("c", "b"), rule(job("n", "a"), "all_done")));
        WorkflowEngine engine = engine();
        tick(engine);
        finir("job-a", "failed");
        finir("job-b", "complete");
        tick(engine);
        tick(engine);
        assertThat(step("c").status()).as("c ne dépend pas de a, mais le run est en échec").isEqualTo(WorkflowRunStep.SKIPPED);
        assertThat(jobsLances()).doesNotContain("job-c");
    }

    @Test
    @DisplayName("failure_policy=downstream : la branche indépendante continue, l'aval de l'échec est sauté, le run finit failed")
    void downstreamNeSauteQueLAval() {
        given(downstream(workflow(job("a"), job("b"), job("c", "b"), job("x", "a"), job("y", "x"), rule(job("n", "a"), "all_done"))));
        WorkflowEngine engine = engine();
        tick(engine);
        finir("job-a", "failed");
        finir("job-b", "complete");
        tick(engine);
        assertThat(jobsLances()).as("c (branche de b) et n (all_done) sont lancés").contains("job-c", "job-n");
        assertThat(step("x").status()).isEqualTo(WorkflowRunStep.SKIPPED);
        assertThat(step("x").error()).isEqualTo(WorkflowEngine.BLOCKED_BY_FAILURE);
        tick(engine);
        assertThat(step("y").status()).as("l'aval de l'aval aussi").isEqualTo(WorkflowRunStep.SKIPPED);
        finir("job-c", "complete");
        finir("job-n", "complete");
        tick(engine);
        tick(engine);
        assertThat(jobsLances()).doesNotContain("job-x", "job-y");
        assertThat(this.store.runs.get("wr-1")).as("une étape a échoué : le run reste en échec").isEqualTo("failed");
    }

    @Test
    @DisplayName("failure_policy=downstream sans aucune règle de déclenchement : les branches indépendantes vont au bout")
    void downstreamSansRegle() {
        given(downstream(workflow(job("a"), job("b"), job("c", "b"), job("x", "a"))));
        WorkflowEngine engine = engine();
        tick(engine);
        finir("job-a", "failed");
        finir("job-b", "complete");
        tick(engine);
        assertThat(jobsLances()).contains("job-c").doesNotContain("job-x");
        finir("job-c", "complete");
        tick(engine);
        tick(engine);
        assertThat(step("c").status()).isEqualTo(WorkflowRunStep.SUCCEEDED);
        assertThat(this.store.runs.get("wr-1")).isEqualTo("failed");
    }

    @Test
    @DisplayName("failure_policy=downstream : une étape derrière une condition all_done qui passe n'est pas sautée")
    void downstreamDerriereUnePorteAllDone() {
        given(downstream(workflow(job("a"), job("b"), rule(job("porte", "a", "b"), "all_done"), job("dbt", "porte"))));
        WorkflowEngine engine = engine();
        tick(engine);
        finir("job-a", "failed");
        finir("job-b", "complete");
        tick(engine);
        finir("job-porte", "complete");
        tick(engine);
        assertThat(jobsLances()).as("dbt ne dépend que de la porte, qui a réussi").contains("job-dbt");
    }

    @Test
    @DisplayName("sans règle de déclenchement, le comportement d'avant est inchangé : un échec arrête la suite")
    void sansRegleInchange() {
        given(workflow(job("a"), job("b", "a"), job("c", "b")));
        WorkflowEngine engine = engine();
        tick(engine);
        finir("job-a", "failed");
        tick(engine);
        tick(engine);
        assertThat(jobsLances()).containsExactly("job-a");
        assertThat(step("b")).isNull();
        assertThat(this.store.runs.get("wr-1")).isEqualTo("failed");
    }

    @Test
    @DisplayName("timeout_seconds : l'étape trop longue est TUÉE et marquée failed avec la raison ; une étape dans les temps est laissée")
    void timeoutTueLEtape() {
        JobTask a = job("a");
        a.setTimeoutSeconds(60);
        given(workflow(a, job("b", "a")));
        WorkflowEngine engine = engine();
        tick(engine);
        later(Duration.ofSeconds(30));
        tick(engine);
        assertThat(this.statuts.values()).as("30 s < 60 s : rien n'est tué").doesNotContain("killed");
        later(Duration.ofSeconds(45));
        tick(engine);
        assertThat(this.statuts.values()).containsOnly("killed");
        assertThat(step("a").status()).isEqualTo(WorkflowRunStep.FAILED);
        assertThat(step("a").error()).contains("timeout").contains("60");
        tick(engine);
        assertThat(jobsLances()).as("b n'est pas lancé : l'échec arrête la suite").containsExactly("job-a");
        assertThat(this.store.runs.get("wr-1")).isEqualTo("failed");
    }

    @Test
    @DisplayName("timeout_seconds : une reprise (retries) repart avec un nouveau délai")
    void timeoutPuisReprise() {
        JobTask a = job("a");
        a.setTimeoutSeconds(60);
        a.setRetries(1);
        a.setRetryDelaySeconds(0);
        given(workflow(a));
        WorkflowEngine engine = engine();
        tick(engine);
        later(Duration.ofSeconds(90));
        tick(engine);
        tick(engine);
        assertThat(jobsLances()).containsExactly("job-a", "job-a");
        assertThat(RunAttempt.attempt(this.lances.get(1))).contains(2);
    }

    @Test
    @DisplayName("paramètres : ceux du run l'emportent sur ceux de l'étape, en JSON dans la métadonnée GRAAL_WORKFLOW_PARAMETERS")
    void parametres() {
        JobTask a = job("a");
        a.setParameters(List.of("env=dev", "taille=10"));
        given(workflow(a, job("b", "a")));
        this.run.setParameters(List.of("env=prod", "date=2026-10-21"));
        WorkflowEngine engine = engine();
        tick(engine);
        assertThat(RunAttempt.parameters(this.lances.getFirst()))
                .contains("{\"env\":\"prod\",\"taille\":\"10\",\"date\":\"2026-10-21\"}");
        finir("job-a", "complete");
        tick(engine);
        assertThat(RunAttempt.parameters(this.lances.get(1))).as("l'étape b reçoit aussi ceux du run")
                .contains("{\"env\":\"prod\",\"date\":\"2026-10-21\"}");
    }

    @Test
    @DisplayName("sans paramètre, aucune métadonnée n'est posée")
    void sansParametre() {
        given(workflow(job("a")));
        tick(engine());
        assertThat(RunAttempt.parameters(this.lances.getFirst())).isEmpty();
    }
}
