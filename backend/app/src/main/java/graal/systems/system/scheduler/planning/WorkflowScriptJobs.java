// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.scheduler.planning;

import graal.systems.core.Metadata;
import graal.systems.core.SystemAuthentications;
import graal.systems.core.Tenant;
import graal.systems.system.BashOptions;
import graal.systems.system.Job;
import graal.systems.system.Project;
import graal.systems.system.ScriptTask;
import graal.systems.system.Task;
import graal.systems.system.Workflow;
import graal.systems.system.adapter.JobRepositoryAdapter;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/**
 * Le job {@code bash} qui porte une {@link ScriptTask} (2026-10-19).
 *
 * <p>Une étape script est exécutée comme un run de job bash ORDINAIRE, par le même chemin que
 * {@code POST /jobs/{id}/runs} ({@code JobManager#createRunForJob}) : pod PSA restricted, NetworkPolicy du
 * run (ADR 0019), image {@code graal.runtime.images.bash} (ADR 0016), quota, usage. Ce job est GÉRÉ par
 * graal :
 * <ul>
 *   <li>un identifiant DÉTERMINISTE par (locataire, workflow, étape) ;</li>
 *   <li>portée {@code system} : absent des listes de jobs et des derniers runs (requêtes
 *   {@code scope = 'user'}), sans affectation de rôle, sans quota {@code JOBS_MAX} ;</li>
 *   <li>AUCUNE identité ({@code identity_id} vide : pas d'init-container qui rappelle l'API, pas de
 *   Secret de run d'identité), AUCUN secret, aucune bibliothèque, aucune variable : le script n'a que
 *   ce qu'il écrit ;</li>
 *   <li>son script est réécrit à chaque lancement d'après le workflow COURANT ; il est supprimé avec
 *   le workflow.</li>
 * </ul>
 */
@Slf4j
final class WorkflowScriptJobs {

    static final String SCOPE = "system";
    static final String META_WORKFLOW = "graal.systems/workflow-id";
    static final String META_STEP = "graal.systems/workflow-step";

    private final JobRepositoryAdapter jobs;

    /**
     * Le type d'instance d'une étape script : le PLUS PETIT du locataire (CPU puis mémoire). Le job géré n'en
     * avait pas, et le gabarit job.yaml.ftl échouait sur `job.options.instanceType` (relevé sur dev le
     * 2026-10-19 : toute étape script finissait « non lancée »). Absent (tests) : aucun type posé.
     */
    private volatile java.util.function.Function<Tenant, Mono<String>> smallestInstanceType = t -> Mono.empty();

    void useInstanceTypes(graal.systems.system.adapter.InstanceTypeRepositoryAdapter instanceTypes) {
        if (instanceTypes != null) {
            this.smallestInstanceType = t -> instanceTypes.findInstanceTypes(t)
                    .sort(java.util.Comparator.comparingDouble(graal.systems.system.InstanceType::getCpus)
                            .thenComparingLong(i -> i.getMemory() == null ? 0 : i.getMemory().toBytes()))
                    .next()
                    .map(graal.systems.system.InstanceType::getId);
        }
    }

    WorkflowScriptJobs(JobRepositoryAdapter jobs) {
        this.jobs = jobs;
    }

    /** L'identifiant du job d'une étape script : stable, propre au locataire, au workflow et à l'étape. */
    static String jobId(String tenantId, String workflowId, String taskName) {
        String key = "graal-workflow-script\u0000" + tenantId + "\u0000" + workflowId + "\u0000" + taskName;
        return UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8)).toString();
    }

    /** Le job tel qu'il doit être pour ce script. */
    static Job desired(Tenant tenant, Workflow workflow, ScriptTask task, Instant now) {
        Job job = new Job();
        job.setId(jobId(tenant.getId(), workflow.getId(), task.getName()));
        job.setProjectId(workflow.getProjectId());
        job.setScope(SCOPE);
        String name = (workflow.getName() == null ? workflow.getId() : workflow.getName()) + " / " + task.getName();
        job.setName(name.length() > 255 ? name.substring(0, 255) : name);
        job.setDescription("Script step \"" + task.getName() + "\" of workflow " + workflow.getId() + " (managed by graal)");
        job.setOwner(SystemAuthentications.SUBJECT);
        job.setIdentityId(null);
        job.setSecrets(List.of());
        job.setLibraries(List.of());
        job.setParameters(List.of());
        job.setCreated(now);
        job.setUpdated(now);
        BashOptions options = new BashOptions();
        options.setLines(new ArrayList<>(Arrays.asList(task.getScript().split("\\r?\\n", -1))));
        job.setOptions(options);
        Metadata metadata = new Metadata();
        metadata.set(META_WORKFLOW, workflow.getId());
        metadata.set(META_STEP, task.getName());
        job.setMetadata(metadata);
        return job;
    }

    /** Crée ou réécrit le job de l'étape ; rend son identifiant. */
    Mono<String> upsert(Tenant tenant, Workflow workflow, ScriptTask task, Instant now) {
        if (this.jobs == null) {
            return Mono.error(new IllegalStateException("no job store: script steps cannot run"));
        }
        Job desired = desired(tenant, workflow, task, now);
        return this.smallestInstanceType.apply(tenant)
                .doOnNext(id -> ((BashOptions) desired.getOptions()).setInstanceType(id))
                .then(Mono.defer(() -> upsert(tenant, workflow, desired)));
    }

    private Mono<String> upsert(Tenant tenant, Workflow workflow, Job wanted) {
        return this.jobs.findJobByJobId(tenant, wanted.getId())
                .flatMap(existing -> rewrite(tenant, existing, wanted))
                .switchIfEmpty(Mono.defer(() -> this.jobs.createJob(tenant, project(workflow), wanted)
                        // Deux runs du même workflow ont pu créer le job en même temps : on réécrit celui qui gagne.
                        .onErrorResume(e -> this.jobs.findJobByJobId(tenant, wanted.getId())
                                .flatMap(existing -> rewrite(tenant, existing, wanted))
                                .switchIfEmpty(Mono.error(e)))))
                .thenReturn(wanted.getId());
    }

    private Mono<Job> rewrite(Tenant tenant, Job existing, Job wanted) {
        // Jamais un job d'utilisateur, jamais un autre projet : l'identifiant est dérivé, une collision
        // n'arrive pas — mais on ne lance pas en système ce qu'on n'a pas soi-même écrit.
        if (!SCOPE.equals(existing.getScope()) || existing.getProjectId() == null
                || !existing.getProjectId().equals(wanted.getProjectId())) {
            return Mono.error(new IllegalStateException("job " + existing.getId() + " is not the managed job of this script step"));
        }
        existing.setName(wanted.getName());
        existing.setDescription(wanted.getDescription());
        existing.setOptions(wanted.getOptions());
        existing.setIdentityId(null);
        existing.setSecrets(List.of());
        existing.setLibraries(List.of());
        existing.setParameters(List.of());
        existing.setMetadata(wanted.getMetadata());
        existing.setUpdated(wanted.getUpdated());
        return this.jobs.updateJob(tenant, existing);
    }

    /** Supprime les jobs gérés des étapes script d'un workflow (suppression du workflow), au mieux. */
    Mono<Void> forget(Tenant tenant, Workflow workflow) {
        if (this.jobs == null || workflow.getTasks() == null) {
            return Mono.empty();
        }
        return Flux.fromIterable(workflow.getTasks())
                .filter(ScriptTask.class::isInstance)
                .map(Task::getName)
                .concatMap(name -> this.jobs.findJobByJobId(tenant, jobId(tenant.getId(), workflow.getId(), name))
                        .filter(job -> SCOPE.equals(job.getScope()))
                        .flatMap(job -> this.jobs.deleteRunForJob(tenant, job).then(this.jobs.deleteJob(tenant, job)))
                        .onErrorResume(e -> {
                            log.warn("workflow {} : job géré de l'étape « {} » non supprimé ({})", workflow.getId(), name, e.toString());
                            return Mono.empty();
                        }))
                .then();
    }

    private static Project project(Workflow workflow) {
        Project project = new Project();
        project.setId(workflow.getProjectId());
        return project;
    }
}
