package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import graal.systems.system.ConnectionBinding;
import graal.systems.system.ConnectionEgressFlow;
import graal.systems.system.DataConnection;
import graal.systems.system.Job;
import graal.systems.system.Project;
import graal.systems.system.RunConnections;
import graal.systems.system.adapter.DataConnectionRepositoryAdapter;
import graal.systems.system.adapter.JobRepositoryAdapter;
import graal.systems.system.adapter.ProjectRepositoryAdapter;
import graal.systems.system.port.ConnectionEgressManagerInputPort;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The outbound flows that the tenant's connections open to runs (2026-11-06, "Firewall" screen of the
 * console).
 *
 * <p>What is authoritative is the NetworkPolicy of a run ({@code RunNetworkPolicies}, ADR 0019), whose
 * destinations come from {@link RunConnections#of} over the connections that the job cites
 * ({@code options.connections}) or binds ({@code options.connection_bindings}, which imply citation,
 * ADR 0109). The same computation is replayed here, one connection at a time, in order to SAY it — nothing
 * is opened or refused by this read, and the tenant's firewall rules ({@code /firewall/rules}) do not come
 * into it.</p>
 *
 * <p>Three reads, whatever the size of the tenant: its projects, its connections, its jobs
 * ({@code scope = user}). Permissions: a connection is read with {@code /project/read} on its project (like
 * {@code GET /projects/{id}/connections}); a job is only named to whoever reads it ({@code /job/read} on it
 * or its project, like {@code GET /jobs}). A member without an assignment receives an empty list.</p>
 */
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class ConnectionEgressManager implements ConnectionEgressManagerInputPort {

    private final ProjectRepositoryAdapter projects;
    private final DataConnectionRepositoryAdapter connections;
    private final JobRepositoryAdapter jobs;
    private final RbacService rbacService;

    @Override
    public Flux<ConnectionEgressFlow> findEgressFlows(Tenant tenant) {
        return this.projects.findProjectsWithUserScope(tenant)
                .filterWhen(project -> this.rbacService.hasPermission(tenant, project, CommonActions.PROJECT_READ))
                .collectMap(Project::getId, project -> project)
                .flatMapMany(readable -> {
                    if (readable.isEmpty()) {
                        return Flux.<ConnectionEgressFlow>empty();
                    }
                    Mono<List<DataConnection>> visible = this.connections.findTenantConnections(tenant)
                            .filter(c -> c.getProjectId() != null && readable.containsKey(c.getProjectId()))
                            .collectList();
                    Mono<List<Job>> users = this.jobs.findJobsWithUserScope(tenant, Optional.empty())
                            .filter(job -> job.getProjectId() != null && readable.containsKey(job.getProjectId()))
                            .filter(job -> !citedConnections(job).isEmpty())
                            .filterWhen(job -> this.rbacService.hasAnyPermissions(tenant, List.of(
                                    Scope.of(CommonActions.JOB, job.getId(), CommonActions.JOB_READ),
                                    Scope.of(CommonActions.PROJECT, job.getProjectId(), CommonActions.JOB_READ))))
                            .collectList();
                    return Mono.zip(visible, users)
                            .flatMapMany(t -> Flux.fromIterable(flows(t.getT1(), t.getT2(), readable)));
                });
    }

    /** The flows, sorted by project name then connection name (the order of the screen). */
    static List<ConnectionEgressFlow> flows(List<DataConnection> connections, List<Job> jobs, Map<String, Project> projects) {
        List<ConnectionEgressFlow> flows = new ArrayList<>();
        List<DataConnection> sorted = new ArrayList<>(connections);
        sorted.sort(Comparator
                .comparing((DataConnection c) -> projectName(projects.get(c.getProjectId())), Comparator.nullsLast(NAMES))
                .thenComparing(DataConnection::getName, Comparator.nullsLast(NAMES))
                .thenComparing(DataConnection::getId, Comparator.nullsLast(Comparator.naturalOrder())));
        for (DataConnection connection : sorted) {
            List<ConnectionEgressFlow.Destination> destinations = List.of();
            String refused = null;
            try {
                destinations = destinations(RunConnections.of(List.of(connection)));
            } catch (graal.systems.core.InternalException e) {
                // The refusal the launch would return (400 RUN_CONNECTION_INVALID): stated, not raised.
                refused = e.getError() == null || e.getError().getMessage() == null ? e.getMessage() : e.getError().getMessage();
            } catch (IllegalArgumentException e) {
                refused = e.getMessage();
            }
            flows.add(new ConnectionEgressFlow(
                    connection.getId(),
                    connection.getName(),
                    connection.getType(),
                    connection.getProjectId(),
                    Boolean.TRUE.equals(connection.getManaged()) ? Boolean.TRUE : null,
                    destinations,
                    uses(connection, jobs),
                    refused));
        }
        return flows;
    }

    /** Name order regardless of accents and case ("Énergie" before "Météo"). */
    private static final Comparator<String> NAMES = (a, b) -> {
        java.text.Collator collator = java.text.Collator.getInstance(java.util.Locale.FRENCH);
        collator.setStrength(java.text.Collator.PRIMARY);
        return collator.compare(a, b);
    };

    private static String projectName(Project project) {
        return project == null ? null : project.getName();
    }

    static List<ConnectionEgressFlow.Destination> destinations(RunConnections.Destinations d) {
        List<ConnectionEgressFlow.Destination> out = new ArrayList<>();
        for (String hostPort : d.hostPorts()) {
            int colon = hostPort.lastIndexOf(':');
            out.add(new ConnectionEgressFlow.Destination(ConnectionEgressFlow.HOST, hostPort.substring(0, colon), null,
                    port(hostPort.substring(colon + 1)), null));
        }
        // ADR 0114, K2 (PR 3): the KDCs of a declared realm (connection read for a run: projected identity).
        for (String hostPort : d.realmKdcs()) {
            int colon = hostPort.lastIndexOf(':');
            out.add(new ConnectionEgressFlow.Destination(ConnectionEgressFlow.HOST, hostPort.substring(0, colon), null,
                    port(hostPort.substring(colon + 1)), null));
        }
        for (String clusterPort : d.clusterPorts()) {
            int colon = clusterPort.lastIndexOf(':');
            out.add(new ConnectionEgressFlow.Destination(ConnectionEgressFlow.CLUSTER, null, clusterPort.substring(0, colon),
                    port(clusterPort.substring(colon + 1)), null));
        }
        for (String fqdn : d.fqdns()) {
            out.add(new ConnectionEgressFlow.Destination(ConnectionEgressFlow.FQDN, fqdn, null, 443, null));
        }
        for (RunConnections.Pinned pinned : d.pinned()) {
            out.add(new ConnectionEgressFlow.Destination(ConnectionEgressFlow.PINNED, pinned.host(), null, pinned.port(), pinned.address()));
        }
        return out;
    }

    private static Integer port(String value) {
        try {
            return Integer.valueOf(value);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** The jobs that cite or bind this connection, by name. */
    private static List<ConnectionEgressFlow.JobUse> uses(DataConnection connection, List<Job> jobs) {
        List<ConnectionEgressFlow.JobUse> uses = new ArrayList<>();
        for (Job job : jobs) {
            // A connection can only be cited by a job of ITS project (RunConnections.select): an id from another
            // project opens nothing to it.
            if (!connection.getProjectId().equals(job.getProjectId())) {
                continue;
            }
            boolean cited = job.getOptions() != null && job.getOptions().getConnections() != null
                    && job.getOptions().getConnections().contains(connection.getId());
            Set<String> roles = new LinkedHashSet<>();
            for (ConnectionBinding binding : bindings(job)) {
                if (connection.getId().equals(binding.getConnectionId()) && binding.getRole() != null) {
                    roles.add(binding.getRole());
                }
            }
            if (cited || !roles.isEmpty()) {
                uses.add(new ConnectionEgressFlow.JobUse(job.getId(), job.getName(), cited ? Boolean.TRUE : null, List.copyOf(roles)));
            }
        }
        uses.sort(Comparator.comparing(ConnectionEgressFlow.JobUse::jobName, Comparator.nullsLast(NAMES)));
        return uses;
    }

    private static List<ConnectionBinding> bindings(Job job) {
        return job.getOptions() == null || job.getOptions().getConnectionBindings() == null
                ? List.of()
                : job.getOptions().getConnectionBindings();
    }

    /** The connections a job names, cited or bound. */
    static Set<String> citedConnections(Job job) {
        Map<String, Boolean> ids = new LinkedHashMap<>();
        if (job.getOptions() != null && job.getOptions().getConnections() != null) {
            job.getOptions().getConnections().forEach(id -> ids.put(id, true));
        }
        bindings(job).forEach(b -> {
            if (b.getConnectionId() != null) {
                ids.put(b.getConnectionId(), true);
            }
        });
        return ids.keySet();
    }
}
