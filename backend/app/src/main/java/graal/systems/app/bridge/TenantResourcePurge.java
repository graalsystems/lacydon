package graal.systems.app.bridge;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.system.Project;
import graal.systems.system.port.DataConnectionManagerInputPort;
import graal.systems.system.port.DataWarehouseManagerInputPort;
import graal.systems.system.port.InfrastructureManagerInputPort;
import graal.systems.system.port.JobManagerInputPort;
import graal.systems.system.port.KerberosIdentityManagerInputPort;
import graal.systems.system.port.ManagedKdcManagerInputPort;
import graal.systems.system.port.ProjectManagerInputPort;
import graal.systems.system.port.SecretManagerInputPort;
import graal.systems.system.port.WorkflowManagerInputPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.Optional;
import java.util.function.Function;

/**
 * The RESOURCES of a deleted tenant ({@code system} context): what {@link TenantDataPurge} did not cover.
 *
 * <h2>The defect this class closes (measured on 2026-11-03)</h2>
 * <p>Deleting the tenant {@code client360} erased its realm, its buckets and its IAM rows, and left behind:
 * its SCHEDULED workflows (they would have kept running), its jobs, its managed warehouse (StatefulSet and Ceph
 * PVC in the customer's namespace), its connections, its 26 to 28 secrets (copies of real credentials), its
 * project and its private infrastructure — sealed kubeconfig included. A reused tenant identifier would have
 * inherited them. {@code dev/smoke/client360/dev.py --retirer} was needed to remove everything by hand, object
 * by object.</p>
 *
 * <h2>How</h2>
 * <p>Through the managers' ports, not through SQL: each also removes what goes with it (Kubernetes objects and
 * volumes of the warehouse with {@code purge}, external vault value of the secret, assignments, search index,
 * quotas). The permissions are the caller's: deleting a tenant is reserved to the platform administrator.</p>
 *
 * <p>Order matters: workflows first (nothing triggers anymore), then jobs, warehouses (they occupy
 * the infrastructure), connections and projects, secrets (the jobs and connections that cite them are gone),
 * the declared Kerberos realms (their identities are gone with the projects), the managed KDC, and finally the
 * private infrastructures (refused as long as a workload occupies them). Each object is isolated: a failure is
 * logged and the rest carries on — same rule as {@link TenantDataPurge}.</p>
 *
 * <p>Each port is optional: the {@code system} context can be switched off by its flag.</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TenantResourcePurge {

    /** One page: a real tenant has a few dozen (client360: 4 workflows, 26 secrets). */
    static final int PAGE = 500;

    private final ObjectProvider<WorkflowManagerInputPort> workflows;
    private final ObjectProvider<JobManagerInputPort> jobs;
    private final ObjectProvider<DataWarehouseManagerInputPort> warehouses;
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
        return with(this.workflows, port -> forEachResource(tenant, "workflow",
                port.findWorkflows(tenant, PageRequest.of(0, PAGE)).flatMapIterable(p -> p.getContent()).map(w -> w.getId()),
                id -> port.deleteWorkflowById(tenant, id)))
                .then(with(this.jobs, port -> forEachResource(tenant, "job",
                        port.findAllJobs(tenant, Optional.empty()).map(j -> j.getId()),
                        id -> port.deleteJobByJobId(tenant, id))))
                .then(with(this.warehouses, port -> forEachResource(tenant, "warehouse",
                        port.findDataWarehouses(tenant, PageRequest.of(0, PAGE)).flatMapIterable(p -> p.getContent()).map(w -> w.getId()),
                        id -> port.deleteDataWarehouseById(tenant, id, true))))
                .then(with(this.projects, port -> port.findProjects(tenant).collectList()
                        .onErrorResume(error -> {
                            log.error("Tenant {}: projects unreadable, neither their connections nor the projects are removed", tenant.getId(), error);
                            return Mono.just(java.util.List.of());
                        })
                        .flatMap(list -> with(this.connections, c -> Flux.fromIterable(list)
                                .concatMap(project -> forEachResource(tenant, "connection",
                                        c.findConnections(tenant, project).map(x -> x.getId()),
                                        id -> c.deleteConnection(tenant, project, id)))
                                .then())
                                .then(forEachResource(tenant, "project", Flux.fromIterable(list).map(Project::getId),
                                        id -> port.deleteProjectById(tenant, id))))))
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
                            log.error("Tenant {}: private infrastructures not removed, they remain in the database", tenant.getId(), error);
                            return Mono.empty();
                        })
                        .then()));
    }

    private static <P> Mono<Void> with(ObjectProvider<P> provider, Function<P, Mono<Void>> action) {
        return Mono.defer(() -> {
            P port = provider.getIfAvailable();
            return port == null ? Mono.<Void>empty() : action.apply(port);
        });
    }

    /** Removes each listed object; a failure of the list or of an object is logged, the rest carries on. */
    private static Mono<Void> forEachResource(Tenant tenant, String what, Flux<String> ids, Function<String, Mono<?>> delete) {
        return ids
                .onErrorResume(error -> {
                    log.error("Tenant {}: list of {}s unreadable, they remain", tenant.getId(), what, error);
                    return Flux.empty();
                })
                .collectList()
                .flatMapMany(Flux::fromIterable)
                .concatMap(id -> delete.apply(id)
                        .then(Mono.just(1))
                        .onErrorResume(error -> {
                            log.error("Tenant {}: {} {} not removed, it remains", tenant.getId(), what, id, error);
                            return Mono.just(0);
                        }))
                .reduce(0, Integer::sum)
                .doOnNext(n -> log.info("Tenant {}: {} {}(s) removed", tenant.getId(), n, what))
                .then();
    }
}
