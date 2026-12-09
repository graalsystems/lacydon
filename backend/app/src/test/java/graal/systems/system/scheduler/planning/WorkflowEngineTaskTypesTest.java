// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.scheduler.planning;

import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import graal.systems.jdbc.cluster.LeaderElection;
import graal.systems.jdbc.cluster.LocalReplicaBus;
import graal.systems.system.BashOptions;
import graal.systems.system.Event;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.RunningWorkflowRun;
import graal.systems.system.Workflow;
import graal.systems.system.WorkflowRun;
import graal.systems.system.WorkflowRunStep;
import graal.systems.system.adapter.JobRepositoryAdapter;
import graal.systems.system.adapter.TenantRegistryAdapter;
import graal.systems.system.adapter.WorkflowRepositoryAdapter;
import graal.systems.system.port.EventManagerInputPort;
import graal.systems.system.port.JobManagerInputPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static graal.systems.system.domain.WorkflowDagTest.condition;
import static graal.systems.system.domain.WorkflowDagTest.error;
import static graal.systems.system.domain.WorkflowDagTest.job;
import static graal.systems.system.domain.WorkflowDagTest.script;
import static graal.systems.system.domain.WorkflowDagTest.sub;
import static graal.systems.system.domain.WorkflowDagTest.waitFor;
import static graal.systems.system.domain.WorkflowDagTest.workflow;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;

/**
 * Les types d'étape repris du legacy (2026-10-19) DANS le moteur en base : script (un run de job bash
 * géré), attente (sans run), condition (saut de branche), erreur (échec du run), sous-workflow (un run
 * de workflow avancé par le même moteur). Même banc que {@link WorkflowEngineTest} : magasin en mémoire
 * aux garanties de la table, gestionnaire de jobs et dépôts simulés.
 */
class WorkflowEngineTaskTypesTest {

    private static final Instant T0 = Instant.parse("2026-10-19T08:00:00Z");

    private final AtomicReference<Instant> clock = new AtomicReference<>(T0);
    private final InMemoryWorkflowRunSteps store = new InMemoryWorkflowRunSteps();
    private final Tenant tenant = new Tenant();
    private JobManagerInputPort jobs;
    private JobRepositoryAdapter jobStore;
    private WorkflowRepositoryAdapter workflows;
    private TenantRegistryAdapter tenants;
    private EventManagerInputPort events;
    /** jobRunId → statut du run de job. */
    private final Map<String, String> statuts = new ConcurrentHashMap<>();
    /** jobRunId → résultats publiés par le run. */
    private final Map<String, Map<String, Object>> resultats = new ConcurrentHashMap<>();
    private final List<JobRun> lances = new CopyOnWriteArrayList<>();
    private final List<Event> emis = new CopyOnWriteArrayList<>();
    /** Les jobs gérés écrits dans le magasin des jobs. */
    private final Map<String, Job> jobsGeres = new ConcurrentHashMap<>();
    private final Map<String, Workflow> wfs = new ConcurrentHashMap<>();
    /** Les runs de workflow, par id. */
    private final Map<String, WorkflowRun> runs = new ConcurrentHashMap<>();
    private final AtomicInteger sequence = new AtomicInteger();

    @BeforeEach
    void before() {
        this.tenant.setId("energie-demo");
        this.jobs = Mockito.mock(JobManagerInputPort.class);
        this.jobStore = Mockito.mock(JobRepositoryAdapter.class);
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
        // Les jobs du projet ; un job géré n'existe que s'il a été écrit dans le magasin.
        Mockito.when(this.jobs.findJobByJobId(any(), anyString())).thenAnswer(inv -> {
            String id = inv.getArgument(1);
            if (this.jobsGeres.containsKey(id)) {
                return Mono.just(this.jobsGeres.get(id));
            }
            if (id.startsWith("job-")) {
                Job job = new Job();
                job.setId(id);
                job.setProjectId("projet-1");
                return Mono.just(job);
            }
            return Mono.empty();
        });
        Mockito.when(this.jobs.findRunByJobIdAndRunId(any(), anyString(), anyString())).thenAnswer(inv -> {
            JobRun found = new JobRun();
            found.setId(inv.getArgument(2));
            found.setStatus(this.statuts.getOrDefault((String) inv.getArgument(2), "running"));
            Map<String, Object> r = this.resultats.get((String) inv.getArgument(2));
            if (r != null) {
                Metadata metadata = new Metadata();
                metadata.set("results", r);
                found.setMetadata(metadata);
            }
            return Mono.just(found);
        });
        Mockito.when(this.jobs.updateRun(any(), any(Job.class), any(), any())).thenAnswer(inv -> {
            JobRun next = inv.getArgument(3);
            this.statuts.put(next.getId(), next.getStatus());
            return Mono.just(next);
        });
        Mockito.when(this.jobStore.findJobByJobId(any(), anyString())).thenAnswer(inv -> Mono.justOrEmpty(this.jobsGeres.get((String) inv.getArgument(1))));
        Mockito.when(this.jobStore.createJob(any(), any(), any())).thenAnswer(inv -> {
            Job job = inv.getArgument(2);
            this.jobsGeres.put(job.getId(), job);
            return Mono.just(job);
        });
        Mockito.when(this.jobStore.updateJob(any(), any())).thenAnswer(inv -> {
            Job job = inv.getArgument(1);
            this.jobsGeres.put(job.getId(), job);
            return Mono.just(job);
        });
        Mockito.when(this.jobStore.deleteRunForJob(any(), any(Job.class))).thenReturn(Mono.empty());
        Mockito.when(this.jobStore.deleteJob(any(), any())).thenAnswer(inv -> {
            this.jobsGeres.remove(inv.<Job>getArgument(1).getId());
            return Mono.empty();
        });
        Mockito.when(this.events.createEventForObjectTypeAndId(any(), any())).thenAnswer(inv -> {
            this.emis.add(inv.getArgument(1));
            return Mono.just(inv.getArgument(1));
        });
        Mockito.when(this.workflows.findWorkflowById(any(), anyString())).thenAnswer(inv -> Mono.justOrEmpty(this.wfs.get((String) inv.getArgument(1))));
        // Le statut d'un run de workflow est celui du magasin (la table workflow_run).
        Mockito.when(this.workflows.findRunByWorkflowIdAndRunId(any(), anyString(), anyString())).thenAnswer(inv -> {
            WorkflowRun run = this.runs.get((String) inv.getArgument(2));
            if (run == null || !run.getWorkflowId().equals(inv.getArgument(1))) {
                return Mono.empty();
            }
            run.setStatus(this.store.runs.get(run.getId()));
            return Mono.just(run);
        });
        Mockito.when(this.workflows.createRunForWorkflow(any(), any(), any())).thenAnswer(inv -> {
            Workflow wf = inv.getArgument(1);
            WorkflowRun child = inv.getArgument(2);
            child.setId("wr-" + wf.getId() + "-" + this.sequence.incrementAndGet());
            child.setWorkflowId(wf.getId());
            child.setProjectId(wf.getProjectId());
            this.runs.put(child.getId(), child);
            this.store.accept(new RunningWorkflowRun("energie-demo", wf.getId(), child.getId(), child.getInfrastructureId(), child.getCreated()));
            return Mono.just(child);
        });
    }

    private WorkflowEngine engine() {
        return new WorkflowEngine(this.store, this.workflows, this.tenants, this.jobs, this.events, LeaderElection.ALWAYS,
                new LocalReplicaBus(), this.clock::get, this.jobStore, true, Duration.ofSeconds(5), Duration.ofHours(24),
                Duration.ofMinutes(2), 50, "http://localhost:8089");
    }

    private Workflow declare(String id, Workflow wf) {
        wf.setId(id);
        wf.setName(id);
        wf.setProjectId("projet-1");
        this.wfs.put(id, wf);
        return wf;
    }

    /** Un run racine du workflow {@code id}, accepté (running). */
    private String start(String id) {
        WorkflowRun run = new WorkflowRun();
        run.setId("wr-racine");
        run.setWorkflowId(id);
        run.setName(id);
        run.setInfrastructureId("infra-1");
        run.setProjectId("projet-1");
        run.setOwner("claire");
        run.setStatus("running");
        run.setCreated(T0);
        this.runs.put(run.getId(), run);
        this.store.accept(new RunningWorkflowRun("energie-demo", id, run.getId(), "infra-1", T0));
        return run.getId();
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

    private WorkflowRunStep etape(String runId, String task) {
        return this.store.steps.values().stream().filter(s -> s.workflowRunId().equals(runId) && s.taskName().equals(task))
                .max(java.util.Comparator.comparingInt(WorkflowRunStep::attempt)).orElse(null);
    }

    private String messageDeFin(String runId) {
        return this.emis.stream().filter(e -> runId.equals(e.getObjectId()) && e.getMetadata().any().get("step") == null
                        && !"started".equals(e.getType()))
                .map(Event::getMessage).findFirst().orElse(null);
    }

    // ------------------------------------------------------------------ script

    @Test
    @DisplayName("script : un run d'un job bash GÉRÉ (portée system, sans identité ni secret, script en lignes), par le chemin d'un run de job, puis la suite")
    void scriptLanceUnJobGere() {
        declare("wf-1", workflow(script("verif", "set -e\necho ok"), job("b", "verif")));
        String run = start("wf-1");
        WorkflowEngine engine = engine();
        tick(engine);

        String jobId = WorkflowScriptJobs.jobId("energie-demo", "wf-1", "verif");
        assertThat(etape(run, "verif").error()).isNull();
        assertThat(jobsLances()).containsExactly(jobId);
        Job gere = this.jobsGeres.get(jobId);
        assertThat(gere.getScope()).isEqualTo("system");
        assertThat(gere.getProjectId()).isEqualTo("projet-1");
        assertThat(gere.getIdentityId()).isNull();
        assertThat(gere.getSecrets()).isEmpty();
        assertThat(gere.getOptions()).isInstanceOfSatisfying(BashOptions.class,
                o -> assertThat(o.getLines()).containsExactly("set -e", "echo ok"));
        assertThat(this.lances.getFirst().getInfrastructureId()).isEqualTo("infra-1");

        finir(jobId, "complete");
        tick(engine);
        assertThat(jobsLances()).containsExactly(jobId, "job-b");
        finir("job-b", "complete");
        tick(engine);
        assertThat(this.store.runs.get(run)).isEqualTo("complete");
    }

    @Test
    @DisplayName("script en échec : le run échoue ; relancé, le job géré est RÉÉCRIT d'après le workflow courant, pas dupliqué")
    void scriptEchecEtReecriture() {
        Workflow wf = declare("wf-1", workflow(script("verif", "exit 1")));
        start("wf-1");
        WorkflowEngine engine = engine();
        tick(engine);
        String jobId = WorkflowScriptJobs.jobId("energie-demo", "wf-1", "verif");
        finir(jobId, "failed");
        tick(engine);
        assertThat(this.store.runs.get("wr-racine")).isEqualTo("failed");

        wf.setTasks(List.of(script("verif", "exit 0")));
        this.store.runs.put("wr-racine", "running");
        this.store.steps.clear();
        tick(engine);
        assertThat(this.jobsGeres).hasSize(1);
        assertThat(((BashOptions) this.jobsGeres.get(jobId).getOptions()).getLines()).containsExactly("exit 0");
    }

    @Test
    @DisplayName("script : un job d'UTILISATEUR à l'identifiant du job géré n'est jamais réécrit ni lancé")
    void scriptNeReecritPasUnJobUtilisateur() {
        declare("wf-1", workflow(script("verif", "echo")));
        start("wf-1");
        String jobId = WorkflowScriptJobs.jobId("energie-demo", "wf-1", "verif");
        Job utilisateur = new Job();
        utilisateur.setId(jobId);
        utilisateur.setProjectId("projet-1");
        utilisateur.setScope("user");
        this.jobsGeres.put(jobId, utilisateur);
        WorkflowEngine engine = engine();
        tick(engine);
        tick(engine);
        assertThat(jobsLances()).isEmpty();
        assertThat(this.store.runs.get("wr-racine")).isEqualTo("failed");
        assertThat(utilisateur.getScope()).isEqualTo("user");
    }

    @Test
    @DisplayName("suppression du workflow : les jobs gérés de ses étapes script partent avec lui")
    void scriptOublie() {
        Workflow wf = declare("wf-1", workflow(script("verif", "echo")));
        start("wf-1");
        WorkflowEngine engine = engine();
        tick(engine);
        assertThat(this.jobsGeres).hasSize(1);
        engine.forget(this.tenant, wf).block();
        assertThat(this.jobsGeres).isEmpty();
    }

    // ------------------------------------------------------------------ attente

    @Test
    @DisplayName("attente : aucun run lancé, l'étape suivante part seulement après l'échéance")
    void attente() {
        declare("wf-1", workflow(waitFor("pause", 600), job("b", "pause")));
        start("wf-1");
        WorkflowEngine engine = engine();
        tick(engine);
        assertThat(etape("wr-racine", "pause").status()).isEqualTo(WorkflowRunStep.RUNNING);
        later(Duration.ofMinutes(5));
        tick(engine);
        assertThat(jobsLances()).as("5 min sur 10 : toujours en attente, aucun pod").isEmpty();
        later(Duration.ofMinutes(6));
        tick(engine);
        assertThat(etape("wr-racine", "pause").status()).isEqualTo(WorkflowRunStep.SUCCEEDED);
        assertThat(jobsLances()).containsExactly("job-b");
    }

    @Test
    @DisplayName("attente jusqu'à une date déjà passée : réussie aussitôt")
    void attenteDateEchue() {
        graal.systems.system.TimeTask jusqua = new graal.systems.system.TimeTask();
        jusqua.setName("pause");
        jusqua.setDepends(List.of());
        jusqua.setUntil(T0.minusSeconds(1));
        declare("wf-1", workflow(jusqua, job("b", "pause")));
        start("wf-1");
        WorkflowEngine engine = engine();
        tick(engine);
        tick(engine);
        assertThat(jobsLances()).containsExactly("job-b");
    }

    // ------------------------------------------------------------------ condition

    @Test
    @DisplayName("condition VRAIE sur les résultats d'un run : la branche part, l'autre est sautée, la jonction part, le run finit complete")
    void conditionVraie() {
        declare("wf-1", workflow(job("a"), condition("si", "steps.a.results.rows > 0", "a"),
                condition("sinon", "!(steps.a.results.rows > 0)", "a"), job("charger", "si"), job("alerter", "sinon"),
                job("fin", "charger", "alerter")));
        start("wf-1");
        WorkflowEngine engine = engine();
        tick(engine);
        this.lances.stream().filter(r -> r.getJobId().equals("job-a")).forEach(r -> this.resultats.put(r.getId(), Map.of("rows", 12)));
        finir("job-a", "complete");
        tick(engine);
        assertThat(etape("wr-racine", "si").status()).isEqualTo(WorkflowRunStep.SUCCEEDED);
        assertThat(etape("wr-racine", "sinon").status()).isEqualTo(WorkflowRunStep.SKIPPED);
        tick(engine);
        assertThat(etape("wr-racine", "alerter").status()).isEqualTo(WorkflowRunStep.SKIPPED);
        assertThat(jobsLances()).containsExactly("job-a", "job-charger");
        finir("job-charger", "complete");
        tick(engine);
        tick(engine);
        assertThat(jobsLances()).containsExactly("job-a", "job-charger", "job-fin");
        finir("job-fin", "complete");
        tick(engine);
        assertThat(this.store.runs.get("wr-racine")).isEqualTo("complete");
    }

    @Test
    @DisplayName("condition FAUSSE : tout ce qui en dépend est sauté, rien n'est lancé, le run finit complete")
    void conditionFausse() {
        declare("wf-1", workflow(job("a"), condition("si", "steps.a.results.rows > 0", "a"), job("b", "si"), job("c", "b")));
        start("wf-1");
        WorkflowEngine engine = engine();
        tick(engine);
        this.lances.forEach(r -> this.resultats.put(r.getId(), Map.of("rows", 0)));
        finir("job-a", "complete");
        for (int i = 0; i < 4; i++) {
            tick(engine);
        }
        assertThat(jobsLances()).containsExactly("job-a");
        assertThat(etape("wr-racine", "b").status()).isEqualTo(WorkflowRunStep.SKIPPED);
        assertThat(etape("wr-racine", "c").status()).isEqualTo(WorkflowRunStep.SKIPPED);
        assertThat(this.store.runs.get("wr-racine")).isEqualTo("complete");
    }

    @Test
    @DisplayName("condition qui ne s'évalue pas (pas un booléen) : l'étape échoue, le run aussi, avec la raison")
    void conditionInevaluable() {
        declare("wf-1", workflow(job("a"), condition("si", "steps.a.results.mode", "a"), job("b", "si")));
        start("wf-1");
        WorkflowEngine engine = engine();
        tick(engine);
        this.lances.forEach(r -> this.resultats.put(r.getId(), Map.of("mode", "full")));
        finir("job-a", "complete");
        tick(engine);
        tick(engine);
        assertThat(jobsLances()).containsExactly("job-a");
        assertThat(this.store.runs.get("wr-racine")).isEqualTo("failed");
        assertThat(messageDeFin("wr-racine")).contains("si").contains("booléen");
    }

    // ------------------------------------------------------------------ erreur

    @Test
    @DisplayName("erreur : le run échoue avec le message, la suite n'est jamais lancée, aucune reprise")
    void erreur() {
        graal.systems.system.ErrorTask boum = error("stop", "données absentes", "a");
        boum.setRetries(3);
        declare("wf-1", workflow(job("a"), boum, job("b", "stop")));
        start("wf-1");
        WorkflowEngine engine = engine();
        tick(engine);
        finir("job-a", "complete");
        tick(engine);
        tick(engine);
        assertThat(jobsLances()).containsExactly("job-a");
        assertThat(this.store.runs.get("wr-racine")).isEqualTo("failed");
        assertThat(messageDeFin("wr-racine")).contains("stop (données absentes)");
        assertThat(this.store.steps.values().stream().filter(s -> s.taskName().equals("stop"))).hasSize(1);
    }

    // ------------------------------------------------------------------ sous-workflow

    @Test
    @DisplayName("sous-workflow : un run de l'enfant (même infrastructure, même lanceur, chaîne des parents), avancé par le moteur ; le parent attend sa fin")
    void sousWorkflow() {
        declare("wf-enfant", workflow(job("e1")));
        declare("wf-1", workflow(sub("enfant", "wf-enfant"), job("apres", "enfant")));
        start("wf-1");
        WorkflowEngine engine = engine();
        tick(engine);

        WorkflowRunStep step = etape("wr-racine", "enfant");
        assertThat(step.status()).isEqualTo(WorkflowRunStep.RUNNING);
        WorkflowRun child = this.runs.get(step.jobRunId());
        assertThat(child.getWorkflowId()).isEqualTo("wf-enfant");
        assertThat(child.getInfrastructureId()).isEqualTo("infra-1");
        assertThat(child.getOwner()).isEqualTo("claire");
        assertThat(child.getMetadata().any()).containsEntry(WorkflowEngine.META_CHAIN, "wf-1")
                .containsEntry(WorkflowEngine.META_PARENT_RUN, "wr-racine");

        tick(engine); // le moteur avance aussi l'enfant : e1 part
        assertThat(jobsLances()).containsExactly("job-e1");
        assertThat(this.store.runs.get(child.getId())).isEqualTo("running");
        finir("job-e1", "complete");
        tick(engine); // l'enfant finit complete
        tick(engine); // le parent le voit, et lance la suite
        assertThat(this.store.runs.get(child.getId())).isEqualTo("complete");
        assertThat(etape("wr-racine", "enfant").status()).isEqualTo(WorkflowRunStep.SUCCEEDED);
        assertThat(jobsLances()).containsExactly("job-e1", "job-apres");
    }

    @Test
    @DisplayName("sous-workflow en échec : le parent échoue")
    void sousWorkflowEnEchec() {
        declare("wf-enfant", workflow(job("e1")));
        declare("wf-1", workflow(sub("enfant", "wf-enfant"), job("apres", "enfant")));
        start("wf-1");
        WorkflowEngine engine = engine();
        tick(engine);
        tick(engine);
        finir("job-e1", "failed");
        for (int i = 0; i < 3; i++) {
            tick(engine);
        }
        assertThat(this.store.runs.get("wr-racine")).isEqualTo("failed");
        assertThat(jobsLances()).containsExactly("job-e1");
    }

    @Test
    @DisplayName("CYCLE à l'exécution (a → b → a, écrit après coup) : le second niveau n'est jamais lancé, le run échoue")
    void cycleRefuseALExecution() {
        declare("wf-a", workflow(sub("vers-b", "wf-b")));
        declare("wf-b", workflow(sub("vers-a", "wf-a")));
        start("wf-a");
        WorkflowEngine engine = engine();
        for (int i = 0; i < 5; i++) {
            tick(engine);
        }
        assertThat(this.runs.values().stream().filter(r -> r.getWorkflowId().equals("wf-a"))).as("aucun second run de wf-a").hasSize(1);
        WorkflowRunStep versA = this.store.steps.values().stream().filter(s -> s.taskName().equals("vers-a")).findFirst().orElseThrow();
        assertThat(versA.status()).isEqualTo(WorkflowRunStep.FAILED);
        assertThat(versA.error()).contains("cycle");
        assertThat(this.store.runs.get("wr-racine")).isEqualTo("failed");
    }

    @Test
    @DisplayName("sous-workflow d'un AUTRE projet : jamais lancé en système")
    void sousWorkflowAutreProjet() {
        Workflow ailleurs = declare("wf-ailleurs", workflow(job("e1")));
        ailleurs.setProjectId("projet-q");
        declare("wf-1", workflow(sub("enfant", "wf-ailleurs")));
        start("wf-1");
        WorkflowEngine engine = engine();
        tick(engine);
        tick(engine);
        assertThat(this.runs).hasSize(1);
        assertThat(this.store.runs.get("wr-racine")).isEqualTo("failed");
    }

    @Test
    @DisplayName("arrêt du parent : le run de l'enfant est arrêté (killed) et ses étapes en cours tuées")
    void arretTueLEnfant() {
        declare("wf-enfant", workflow(job("e1")));
        Workflow parent = declare("wf-1", workflow(sub("enfant", "wf-enfant")));
        start("wf-1");
        WorkflowEngine engine = engine();
        tick(engine);
        tick(engine);
        String child = etape("wr-racine", "enfant").jobRunId();
        assertThat(jobsLances()).containsExactly("job-e1");
        this.store.runs.put("wr-racine", "killed");
        engine.stop(this.tenant, parent, "wr-racine").block();
        assertThat(this.store.runs.get(child)).isEqualTo("killed");
        assertThat(this.statuts.values()).containsOnly("killed");
    }
}
