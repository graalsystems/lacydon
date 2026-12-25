package graal.systems.app.bridge;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.FeatureDisabledException;
import graal.systems.core.Tenant;
import graal.systems.system.Project;
import graal.systems.system.port.BucketManagerInputPort;
import graal.systems.system.port.DataConnectionManagerInputPort;
import graal.systems.system.port.DataStoreManagerInputPort;
import graal.systems.system.port.DataWarehouseManagerInputPort;
import graal.systems.system.port.DeviceManagerInputPort;
import graal.systems.system.port.EndpointManagerInputPort;
import graal.systems.system.port.ExperimentManagerInputPort;
import graal.systems.system.port.InfrastructureManagerInputPort;
import graal.systems.system.port.JobManagerInputPort;
import graal.systems.system.port.KerberosIdentityManagerInputPort;
import graal.systems.system.port.ManagedKdcManagerInputPort;
import graal.systems.system.port.ModelManagerInputPort;
import graal.systems.system.port.ProjectManagerInputPort;
import graal.systems.system.port.RuntimeManagerInputPort;
import graal.systems.system.port.SecretManagerInputPort;
import graal.systems.system.port.StreamManagerInputPort;
import graal.systems.system.port.TenantLakeInputPort;
import graal.systems.system.port.TriggerManagerInputPort;
import graal.systems.system.port.WorkflowManagerInputPort;
import graal.systems.system.port.WorkspaceManagerInputPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/**
 * The RESOURCES of a deleted tenant ({@code system} context): everything that lives outside the database, or runs.
 * The rows themselves are {@link TenantRowPurge}'s.
 *
 * <h2>The defect this class closes (measured on 2026-11-03)</h2>
 * <p>Deleting a tenant erased its realm, its buckets and its IAM rows, and left behind its SCHEDULED workflows (they
 * would have kept running), its jobs, its managed warehouse (StatefulSet and volume), its connections, its secrets,
 * its project and its private infrastructure — sealed kubeconfig included.</p>
 *
 * <h2>How</h2>
 * <p>Through the managers' ports, not through SQL: each also removes what goes with it (Kubernetes objects and
 * volumes with {@code purge}, registry entries, external vault values, object storage). The permissions are the
 * caller's: deleting a tenant is reserved to the platform administrator.</p>
 *
 * <p>Order matters: what triggers first, then what runs, then what it uses (buckets, projects and their
 * connections, Kerberos, secrets), and the private infrastructures last (refused as long as a workload occupies
 * them). Each object is isolated: a failure is logged and the rest carries on. A list is read to its last page
 * before anything is removed, then read again until it offers nothing that has not been tried: an object that
 * cannot be removed is tried once.</p>
 *
 * <p>Each port is optional: the {@code system} context can be switched off by its flag.</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TenantResourcePurge {

    static final int PAGE = 500;

    /** A target that never answers must not hold back everything that comes after it. */
    static final Duration ONE_OBJECT = Duration.ofMinutes(5);

    private final ObjectProvider<TriggerManagerInputPort> triggers;
    private final ObjectProvider<WorkflowManagerInputPort> workflows;
    private final ObjectProvider<JobManagerInputPort> jobs;
    private final ObjectProvider<RuntimeManagerInputPort> runtimes;
    private final ObjectProvider<EndpointManagerInputPort> endpoints;
    private final ObjectProvider<StreamManagerInputPort> streams;
    private final ObjectProvider<WorkspaceManagerInputPort> workspaces;
    private final ObjectProvider<DeviceManagerInputPort> devices;
    private final ObjectProvider<DataStoreManagerInputPort> dataStores;
    private final ObjectProvider<DataWarehouseManagerInputPort> warehouses;
    private final ObjectProvider<TenantLakeInputPort> lake;
    private final ObjectProvider<ModelManagerInputPort> models;
    private final ObjectProvider<ExperimentManagerInputPort> experiments;
    private final ObjectProvider<BucketManagerInputPort> buckets;
    private final ObjectProvider<DataConnectionManagerInputPort> connections;
    private final ObjectProvider<ProjectManagerInputPort> projects;
    private final ObjectProvider<SecretManagerInputPort> secrets;
    private final ObjectProvider<InfrastructureManagerInputPort> infrastructures;
    /** The managed Kerberos KDC (ADR 0114): its objects live in a private infrastructure, removed right after. */
    private final ObjectProvider<ManagedKdcManagerInputPort> kdcs;
    /**
     * ADR 0114, lot K2: the tenant's DECLARED Kerberos realms, after its projects (their identities leave with them,
     * {@code ProjectManager}) — a realm designated by a remaining identity is refused (409) and logged.
     */
    private final ObjectProvider<KerberosIdentityManagerInputPort> kerberosRealms;

    public Mono<Void> purge(Tenant tenant) {
        return projectsOf(tenant).flatMap(list -> running(tenant, list)
                .then(lake(tenant))
                .then(used(tenant, list)));
    }

    private Mono<List<Project>> projectsOf(Tenant tenant) {
        return Mono.defer(() -> {
            ProjectManagerInputPort port = this.projects.getIfAvailable();
            if (port == null) {
                return Mono.just(List.<Project>of());
            }
            return port.findProjects(tenant).collectList().onErrorResume(error -> {
                log.error("Tenant {}: projects unreadable, what they contain is not removed through its manager", tenant.getId(), error);
                return Mono.just(List.of());
            });
        });
    }

    /** What triggers, then what runs. */
    private Mono<Void> running(Tenant tenant, List<Project> list) {
        return with(this.triggers, port -> eachProject(list, project -> forEachResource(tenant, "trigger",
                port.findTriggers(tenant, project.getId()).map(t -> t.getId()),
                id -> port.deleteTrigger(tenant, id))))
                .then(with(this.workflows, port -> forEachResource(tenant, "workflow",
                        allPages(page -> port.findWorkflows(tenant, page), w -> w.getId()),
                        id -> port.deleteWorkflowById(tenant, id))))
                .then(with(this.jobs, port -> forEachResource(tenant, "job",
                        port.findAllJobs(tenant, Optional.empty()).map(j -> j.getId()),
                        id -> port.deleteJobByJobId(tenant, id))))
                // The platform's own runtimes are listed with the tenant's: only the latter go (their build job).
                .then(with(this.runtimes, port -> forEachResource(tenant, "runtime",
                        port.findRuntimes(tenant).filter(r -> tenant.getId().equals(r.getTenantId())).map(r -> r.getId()),
                        id -> port.deleteRuntimeById(tenant, id))))
                .then(with(this.endpoints, port -> eachProject(list, project -> forEachResource(tenant, "endpoint",
                        allPages(page -> port.findEndpoints(tenant, project, page), e -> e.getId()),
                        id -> port.deleteEndpointById(tenant, project, id)))))
                .then(with(this.streams, port -> forEachResource(tenant, "stream",
                        allPages(page -> port.findStreams(tenant, page), s -> s.getId()),
                        id -> port.deleteStreamById(tenant, id))))
                // Sessions are workspaces: their pods go here, their rows with the others.
                .then(with(this.workspaces, port -> forEachResource(tenant, "workspace",
                        allPages(page -> port.findWorkspaces(tenant, page), w -> w.getId()),
                        id -> port.deleteWorkspaceById(tenant, id))))
                .then(with(this.devices, port -> forEachResource(tenant, "device",
                        port.findAllDevices(tenant).map(d -> d.getId()),
                        id -> port.deleteDeviceById(tenant, id))))
                .then(with(this.dataStores, port -> forEachResource(tenant, "data store",
                        allPages(page -> port.findDataStores(tenant, page), d -> d.getId()),
                        id -> port.deleteDataStore(tenant, id, true))))
                .then(with(this.warehouses, port -> forEachResource(tenant, "warehouse",
                        allPages(page -> port.findDataWarehouses(tenant, page), w -> w.getId()),
                        id -> port.deleteDataWarehouseById(tenant, id, true))));
    }

    /** The tables and files of the lake, once nothing of the tenant writes to them any more. */
    private Mono<Void> lake(Tenant tenant) {
        return with(this.lake, port -> port.forgetTenantLake(tenant)
                .onErrorResume(error -> {
                    if (error instanceof FeatureDisabledException) {
                        log.debug("Tenant {}: no lake to remove, the feature is off", tenant.getId());
                    } else {
                        log.error("Tenant {}: lake not removed, its tables and files remain", tenant.getId(), error);
                    }
                    return Mono.empty();
                }));
    }

    /** What the workloads used, and what contained them. */
    private Mono<Void> used(Tenant tenant, List<Project> list) {
        // Models and experiments may live in an external registry.
        return with(this.models, port -> forEachResource(tenant, "model",
                allPages(page -> port.findModels(tenant, page, Optional.empty()), m -> m.getId()),
                id -> port.deleteModelById(tenant, id)))
                .then(with(this.experiments, port -> eachProject(list, project -> forEachResource(tenant, "experiment",
                        allPages(page -> port.findExperiments(tenant, project, page, Optional.empty()), e -> e.getId()),
                        id -> port.deleteExperimentById(tenant, project, id)))))
                .then(with(this.buckets, port -> forEachResource(tenant, "bucket",
                        port.findBuckets(tenant).map(b -> b.getId()),
                        id -> port.deleteBucketById(tenant, id))))
                .then(with(this.connections, port -> eachProject(list, project -> forEachResource(tenant, "connection",
                        port.findConnections(tenant, project).map(c -> c.getId()),
                        id -> port.deleteConnection(tenant, project, id)))))
                .then(with(this.projects, port -> forEachResource(tenant, "project",
                        Flux.fromIterable(list).map(Project::getId),
                        id -> unlock(port, tenant, list, id).then(Mono.defer(() -> port.deleteProjectById(tenant, id))))))
                // Security review of #941, no. 3: just before the realms, ALL the tenant's identities (by tenant_id),
                // whatever the outcome of each project's purge (ProjectManager swallows its failure) — otherwise a realm
                // still designated would remain (409).
                .then(with(this.kerberosRealms, port -> port.internalPurgeTenantIdentities(tenant)
                        .doOnNext(n -> log.info("Tenant {}: {} Kerberos identity(ies) removed", tenant.getId(), n))
                        .onErrorResume(error -> {
                            log.error("Tenant {}: Kerberos identities not removed, their realms remain", tenant.getId(), error);
                            return Mono.empty();
                        })
                        .then()))
                .then(with(this.kerberosRealms, port -> forEachResource(tenant, "realm Kerberos",
                        port.findRealms(tenant).filter(r -> !r.isManaged()).map(r -> r.getId()),
                        id -> port.deleteRealm(tenant, id))))
                .then(with(this.kdcs, port -> port.deleteKdc(tenant)
                        .doOnNext(deleted -> log.info("Tenant {}: managed Kerberos KDC removed", tenant.getId()))
                        .onErrorResume(error -> {
                            log.error("Tenant {}: managed Kerberos KDC not removed, its objects and its root key remain", tenant.getId(), error);
                            return Mono.empty();
                        })
                        .then()))
                .then(with(this.secrets, port -> forEachResource(tenant, "secret",
                        port.findSecrets(tenant).map(s -> s.getId()),
                        id -> port.deleteSecretById(tenant, id))))
                .then(with(this.infrastructures, port -> port.deletePrivateInfrastructuresOfTenant(tenant)
                        .doOnNext(n -> log.info("Tenant {}: {} private infrastructure(s) removed", tenant.getId(), n))
                        .onErrorResume(error -> {
                            log.error("Tenant {}: private infrastructures not removed, what was installed for them remains", tenant.getId(), error);
                            return Mono.empty();
                        })
                        .then()));
    }

    /** The lock protects a project from its members' mistakes, not from the deletion of its organization. */
    private static Mono<Void> unlock(ProjectManagerInputPort port, Tenant tenant, List<Project> list, String id) {
        return Flux.fromIterable(list)
                .filter(project -> project.getId().equals(id) && project.isLocked())
                .concatMap(project -> {
                    project.setLocked(false);
                    return port.updateProject(tenant, project, project);
                })
                .then();
    }

    private static <P> Mono<Void> with(ObjectProvider<P> provider, Function<P, Mono<Void>> action) {
        return Mono.defer(() -> {
            P port = provider.getIfAvailable();
            return port == null ? Mono.<Void>empty() : action.apply(port);
        });
    }

    private static Mono<Void> eachProject(List<Project> list, Function<Project, Mono<Void>> action) {
        return Flux.fromIterable(list).concatMap(action).then();
    }

    /** Every page, to the first one that brings nothing new (the last, or a list that ignores the page asked). */
    private static <T> Flux<String> allPages(Function<Pageable, Mono<Page<T>>> find, Function<T, String> id) {
        return Flux.defer(() -> {
            Set<String> seen = new HashSet<>();
            return Flux.range(0, Integer.MAX_VALUE)
                    .concatMap(number -> find.apply(PageRequest.of(number, PAGE))
                            .map(page -> page.getContent().stream().map(id).filter(seen::add).toList())
                            .defaultIfEmpty(List.of()), 1)
                    .takeWhile(ids -> !ids.isEmpty())
                    .concatMapIterable(ids -> ids);
        });
    }

    /** Removes each listed object once; a failure of the list or of an object is logged, the rest carries on. */
    private static Mono<Void> forEachResource(Tenant tenant, String what, Flux<String> ids, Function<String, Mono<?>> delete) {
        Set<String> tried = new HashSet<>();
        Mono<Long> round = ids
                .onErrorResume(error -> {
                    // A feature that is off has nothing outside to remove.
                    if (error instanceof FeatureDisabledException) {
                        log.debug("Tenant {}: no {} to remove, the feature is off", tenant.getId(), what);
                    } else {
                        log.error("Tenant {}: list of {}s unreadable, they remain", tenant.getId(), what, error);
                    }
                    return Flux.empty();
                })
                .filter(tried::add)
                // Read whole before the first removal: one transaction is one connection.
                .collectList()
                .flatMapMany(Flux::fromIterable)
                .concatMap(id -> Mono.defer(() -> delete.apply(id))
                        .timeout(ONE_OBJECT)
                        .then(Mono.just(1))
                        .onErrorResume(error -> {
                            log.error("Tenant {}: {} {} not removed, it remains", tenant.getId(), what, id, error);
                            return Mono.just(0);
                        }))
                .count();
        // A list may move under the removals: read again as long as it offers something new.
        return round.expand(n -> n > 0 ? round : Mono.empty())
                .reduce(0L, Long::sum)
                .filter(n -> n > 0)
                .doOnNext(n -> log.info("Tenant {}: {} {}(s) handled", tenant.getId(), n, what))
                .then();
    }
}
