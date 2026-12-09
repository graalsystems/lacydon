package graal.systems.system.timeline.local;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.core.User;
import graal.systems.system.Device;
import graal.systems.system.Endpoint;
import graal.systems.system.Experiment;
import graal.systems.system.Follow;
import graal.systems.system.Infrastructure;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.Project;
import graal.systems.system.SocialResource;
import graal.systems.system.TimelineActivity;
import graal.systems.system.Workflow;
import graal.systems.system.WorkflowRun;
import graal.systems.system.adapter.ActivityRepositoryAdapter;
import graal.systems.system.adapter.SocialRepositoryAdapter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Les activités que le DOMAINE écrit en effet de bord de ses écritures (création, modification,
 * suppression d'un projet, d'un job, d'un workflow, d'une expérience, d'un endpoint ; lancement d'un
 * run), dans {@code s_system.activity} — la timeline que lit {@code GET /activities} (feat/social,
 * 2026-10-06). Les activités viennent donc des points d'écriture existants des gestionnaires, pas du
 * journal d'audit ({@code s_iam.audit_action} trace une requête HTTP — méthode, chemin, statut —, pas
 * un fait métier nommé avec sa cible et son projet) : rien n'est écrit deux fois.
 *
 * <p>Jusqu'au 2026-10-06 c'était un bouchon ({@code Mono.empty()} partout) : la timeline était hors du
 * périmètre v1.</p>
 *
 * <h2>Une écriture d'activité ne fait JAMAIS échouer l'opération qui la déclenche</h2>
 * <p>Ces appels sont des notifications en aval d'une écriture réussie. Chaque méthode est différée
 * ({@code Mono.defer}), rend vide sur un argument manquant, et avale (journal WARN) l'échec de son
 * insertion : un projet créé reste créé si la timeline est indisponible. Le correctif S3 du bouchon
 * reste donc vrai — {@code Mono.just(null)} levait à la construction, avant tout {@code onErrorResume}
 * de l'appelant ; {@code R2dbcActivityRepositoryAdapterImplTest} appelle toutes les méthodes avec des
 * arguments nuls.</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class R2dbcActivityRepositoryAdapterImpl implements ActivityRepositoryAdapter {

    private final SocialRepositoryAdapter socialRepositoryAdapter;

    // --- abonnements implicites ----------------------------------------------------------------

    /** Le créateur d'un projet le suit (comme dans l'ancien service) ; sans activité : la création en porte déjà une. */
    @Override
    public Mono<Void> follow(Tenant tenant, User actor, Project target) {
        return Mono.defer(() -> {
            if (tenant == null || actor == null || actor.getId() == null || target == null || target.getId() == null) {
                return Mono.<Void>empty();
            }
            return this.socialRepositoryAdapter.createFollow(new Follow(UUID.randomUUID().toString(), tenant.getId(),
                            SocialResource.PROJECT, target.getId(), actor.getId(), Instant.now()))
                    .then();
        }).onErrorResume(e -> lost("projectfollow", e));
    }

    @Override
    public Mono<Void> follow(Tenant tenant, User actor, User target) {
        return Mono.defer(() -> {
            if (tenant == null || actor == null || actor.getId() == null || target == null || target.getId() == null
                    || actor.getId().equals(target.getId())) {
                return Mono.<Void>empty();
            }
            Follow follow = new Follow(UUID.randomUUID().toString(), tenant.getId(), SocialResource.USER, target.getId(), actor.getId(), Instant.now());
            return this.socialRepositoryAdapter.createFollow(follow)
                    .flatMap(inserted -> inserted
                            ? write(tenant, actor, "userfollow", SocialResource.USER, target.getId(), target.getUsername(), null, Map.of())
                            : Mono.<Void>empty());
        }).onErrorResume(e -> lost("userfollow", e));
    }

    // --- projets -------------------------------------------------------------------------------

    @Override
    public Mono<Void> createProject(Tenant tenant, User actor, Project project) {
        return project(tenant, actor, "projectcreation", project);
    }

    @Override
    public Mono<Void> deleteProject(Tenant tenant, User actor, Project project) {
        return project(tenant, actor, "projectdeletion", project);
    }

    @Override
    public Mono<Void> updateProject(Tenant tenant, User actor, Project oldProject, Project newProject) {
        return project(tenant, actor, "projectupdate", newProject != null ? newProject : oldProject);
    }

    private Mono<Void> project(Tenant tenant, User actor, String verb, Project project) {
        return Mono.defer(() -> project == null ? Mono.<Void>empty()
                : write(tenant, actor, verb, SocialResource.PROJECT, project.getId(), project.getName(), null, Map.of()));
    }

    // --- ressources d'un projet ----------------------------------------------------------------

    @Override
    public Mono<Void> createJob(Tenant tenant, User actor, Project project, Job job) {
        return job(tenant, actor, "jobcreation", project, job, Map.of());
    }

    @Override
    public Mono<Void> deleteJob(Tenant tenant, User actor, Project project, Job job) {
        return job(tenant, actor, "jobdeletion", project, job, Map.of());
    }

    @Override
    public Mono<Void> updateJob(Tenant tenant, User actor, Project project, Job oldJob, Job newJob) {
        return job(tenant, actor, "jobupdate", project, newJob != null ? newJob : oldJob, Map.of());
    }

    @Override
    public Mono<Void> createJobRun(Tenant tenant, User actor, Project project, Job job, JobRun run, Infrastructure infrastructure) {
        return Mono.defer(() -> job(tenant, actor, "jobrun", project, job,
                run(run == null ? null : run.getId(), run == null ? null : run.getName(), "infrastructure", infrastructure == null ? null : infrastructure.getId())));
    }

    @Override
    public Mono<Void> createJobRun(Tenant tenant, User actor, Project project, Job job, JobRun run, Device device) {
        return Mono.defer(() -> job(tenant, actor, "jobrun", project, job,
                run(run == null ? null : run.getId(), run == null ? null : run.getName(), "device", device == null ? null : device.getId())));
    }

    private Mono<Void> job(Tenant tenant, User actor, String verb, Project project, Job job, Map<String, Object> extra) {
        return Mono.defer(() -> job == null ? Mono.<Void>empty()
                : write(tenant, actor, verb, SocialResource.JOB, job.getId(), job.getName(), parent(project, job.getProjectId()), extra));
    }

    @Override
    public Mono<Void> createWorkflow(Tenant tenant, User actor, Project project, Workflow workflow) {
        return workflow(tenant, actor, "workflowcreation", project, workflow, Map.of());
    }

    @Override
    public Mono<Void> deleteWorkflow(Tenant tenant, User actor, Project project, Workflow workflow) {
        return workflow(tenant, actor, "workflowdeletion", project, workflow, Map.of());
    }

    @Override
    public Mono<Void> updateWorkflow(Tenant tenant, User actor, Project project, Workflow oldWorkflow, Workflow newWorkflow) {
        return workflow(tenant, actor, "workflowupdate", project, newWorkflow != null ? newWorkflow : oldWorkflow, Map.of());
    }

    @Override
    public Mono<Void> createWorkflowRun(Tenant tenant, User actor, Project project, Workflow workflow, WorkflowRun run, Infrastructure infrastructure) {
        return Mono.defer(() -> workflow(tenant, actor, "workflowrun", project, workflow,
                run(run == null ? null : run.getId(), run == null ? null : run.getName(), "infrastructure", infrastructure == null ? null : infrastructure.getId())));
    }

    @Override
    public Mono<Void> createWorkflowRun(Tenant tenant, User actor, Project project, Workflow workflow, WorkflowRun run, Device device) {
        return Mono.defer(() -> workflow(tenant, actor, "workflowrun", project, workflow,
                run(run == null ? null : run.getId(), run == null ? null : run.getName(), "device", device == null ? null : device.getId())));
    }

    private Mono<Void> workflow(Tenant tenant, User actor, String verb, Project project, Workflow workflow, Map<String, Object> extra) {
        return Mono.defer(() -> workflow == null ? Mono.<Void>empty()
                : write(tenant, actor, verb, SocialResource.WORKFLOW, workflow.getId(), workflow.getName(), parent(project, workflow.getProjectId()), extra));
    }

    @Override
    public Mono<Void> createExperiment(Tenant tenant, User actor, Project project, Experiment experiment) {
        return experiment(tenant, actor, "experimentcreation", project, experiment);
    }

    @Override
    public Mono<Void> deleteExperiment(Tenant tenant, User actor, Project project, Experiment experiment) {
        return experiment(tenant, actor, "experimentdeletion", project, experiment);
    }

    @Override
    public Mono<Void> updateExperiment(Tenant tenant, User actor, Project project, Experiment oldExperiment, Experiment newExperiment) {
        return experiment(tenant, actor, "experimentupdate", project, newExperiment != null ? newExperiment : oldExperiment);
    }

    private Mono<Void> experiment(Tenant tenant, User actor, String verb, Project project, Experiment experiment) {
        return Mono.defer(() -> experiment == null ? Mono.<Void>empty()
                : write(tenant, actor, verb, SocialResource.EXPERIMENT, experiment.getId(), experiment.getName(), parent(project, experiment.getProjectId()), Map.of()));
    }

    @Override
    public Mono<Void> createEndpoint(Tenant tenant, User actor, Project project, Endpoint endpoint) {
        return endpoint(tenant, actor, "endpointcreation", project, endpoint);
    }

    @Override
    public Mono<Void> deleteEndpoint(Tenant tenant, User actor, Project project, Endpoint endpoint) {
        return endpoint(tenant, actor, "endpointdeletion", project, endpoint);
    }

    @Override
    public Mono<Void> updateEndpoint(Tenant tenant, User actor, Project project, Endpoint oldEndpoint, Endpoint newEndpoint) {
        return endpoint(tenant, actor, "endpointupdate", project, newEndpoint != null ? newEndpoint : oldEndpoint);
    }

    private Mono<Void> endpoint(Tenant tenant, User actor, String verb, Project project, Endpoint endpoint) {
        return Mono.defer(() -> endpoint == null ? Mono.<Void>empty()
                : write(tenant, actor, verb, SocialResource.ENDPOINT, endpoint.getId(), endpoint.getName(), parent(project, null), Map.of()));
    }

    // --- écriture ------------------------------------------------------------------------------

    /** Le projet d'une ressource : celui que l'appelant passe, sinon l'identifiant que la ressource porte. */
    private static Project parent(Project project, String projectId) {
        if (project != null && project.getId() != null) {
            return project;
        }
        if (projectId == null) {
            return null;
        }
        Project byId = new Project();
        byId.setId(projectId);
        return byId;
    }

    private static Map<String, Object> run(String id, String name, String targetKind, String targetId) {
        Map<String, Object> extra = new LinkedHashMap<>();
        Map<String, Object> run = new LinkedHashMap<>();
        if (id != null) {
            run.put("id", id);
        }
        if (name != null) {
            run.put("name", name);
        }
        extra.put("run", run);
        if (targetId != null) {
            extra.put(targetKind, Map.of("id", targetId));
        }
        return extra;
    }

    private Mono<Void> write(Tenant tenant, User actor, String verb, String type, String id, String name, Project project, Map<String, Object> extra) {
        return Mono.defer(() -> {
            if (tenant == null || tenant.getId() == null || id == null) {
                return Mono.<Void>empty();
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("verb", verb);
            data.put("type", type);
            if (actor != null && actor.getId() != null) {
                Map<String, Object> actorData = new LinkedHashMap<>();
                actorData.put("id", actor.getId());
                putIfPresent(actorData, "username", actor.getUsername());
                putIfPresent(actorData, "firstname", actor.getFirstname());
                putIfPresent(actorData, "lastname", actor.getLastname());
                data.put("actor", actorData);
            }
            Map<String, Object> target = new LinkedHashMap<>();
            target.put("type", type);
            target.put("id", id);
            putIfPresent(target, "name", name);
            data.put("target", target);
            String parentId = project == null ? null : project.getId();
            if (parentId != null) {
                Map<String, Object> parent = new LinkedHashMap<>();
                parent.put("type", SocialResource.PROJECT);
                parent.put("id", parentId);
                putIfPresent(parent, "name", project.getName());
                data.put("parent", parent);
            }
            data.putAll(extra);
            TimelineActivity activity = new TimelineActivity(UUID.randomUUID().toString(), tenant.getId(), Instant.now(), verb,
                    actor == null ? null : actor.getId(), type, id,
                    parentId == null ? null : SocialResource.PROJECT, parentId,
                    parentId == null ? null : SocialResource.PROJECT, parentId,
                    data, List.of());
            return this.socialRepositoryAdapter.createActivity(activity).then();
        }).onErrorResume(e -> lost(verb, e));
    }

    private static void putIfPresent(Map<String, Object> map, String key, Object value) {
        if (value != null) {
            map.put(key, value);
        }
    }

    private static Mono<Void> lost(String verb, Throwable e) {
        log.warn("activité {} non écrite : {}", verb, e.toString());
        return Mono.empty();
    }
}
