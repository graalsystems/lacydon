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
import graal.systems.system.domain.LaunchFailures;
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
 * The {@code bash} job that carries a {@link ScriptTask} (2026-10-19).
 *
 * <p>A script step is executed like an ORDINARY bash job run, through the same path as
 * {@code POST /jobs/{id}/runs} ({@code JobManager#createRunForJob}): PSA restricted pod, run NetworkPolicy
 * (ADR 0019), {@code graal.runtime.images.bash} image (ADR 0016), quota, usage. This job is MANAGED by
 * graal:
 * <ul>
 *   <li>a DETERMINISTIC ID per (tenant, workflow, step);</li>
 *   <li>{@code system} scope: absent from job lists and latest runs ({@code scope = 'user'}
 *   queries), without role assignment, without the {@code JOBS_MAX} quota;</li>
 *   <li>NO identity ({@code identity_id} empty: no init container calling the API back, no identity
 *   run Secret), NO secret, no library, no variable: the script only has
 *   what it writes;</li>
 *   <li>its script is rewritten at each launch from the CURRENT workflow; it is deleted with
 *   the workflow.</li>
 * </ul>
 */
@Slf4j
final class WorkflowScriptJobs {

    static final String SCOPE = "system";
    static final String META_WORKFLOW = "graal.systems/workflow-id";
    static final String META_STEP = "graal.systems/workflow-step";

    private final JobRepositoryAdapter jobs;

    /**
     * The instance type of a script step: the SMALLEST of the tenant (CPU then memory). The managed job had
     * none, and the job.yaml.ftl template failed on `job.options.instanceType` (noted on dev on
     * 2026-10-19: every script step ended "not launched"). Absent (tests): no type set.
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

    /** The job ID of a script step: stable, specific to the tenant, the workflow and the step. */
    static String jobId(String tenantId, String workflowId, String taskName) {
        String key = "graal-workflow-script\u0000" + tenantId + "\u0000" + workflowId + "\u0000" + taskName;
        return UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8)).toString();
    }

    /** The job as it must be for this script. */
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

    /** Creates or rewrites the step's job; returns its ID. */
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
                        // Two runs of the same workflow may have created the job at the same time: we rewrite the one that wins.
                        .onErrorResume(e -> this.jobs.findJobByJobId(tenant, wanted.getId())
                                .flatMap(existing -> rewrite(tenant, existing, wanted))
                                .switchIfEmpty(Mono.error(e)))))
                .thenReturn(wanted.getId());
    }

    private Mono<Job> rewrite(Tenant tenant, Job existing, Job wanted) {
        // Never a user job, never another project: the ID is derived, a collision
        // does not happen — but we do not launch as system what we did not write ourselves.
        if (!SCOPE.equals(existing.getScope()) || existing.getProjectId() == null
                || !existing.getProjectId().equals(wanted.getProjectId())) {
            return Mono.error(new LaunchFailures.Refusal("job " + existing.getId() + " is not the managed job of this script step"));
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

    /** Deletes the managed jobs of a workflow's script steps (workflow deletion), best effort. */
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
                            log.warn("workflow {}: managed job of step '{}' not deleted ({})", workflow.getId(), name, e.toString());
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
