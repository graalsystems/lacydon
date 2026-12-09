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
 * Les flux sortants que les connexions du locataire ouvrent aux runs (2026-11-06, écran « Pare-feu » de la console).
 *
 * <p>Ce qui fait foi est la NetworkPolicy d'un run ({@code RunNetworkPolicies}, ADR 0019), dont les destinations
 * sortent de {@link RunConnections#of} sur les connexions que le job cite ({@code options.connections}) ou lie
 * ({@code options.connection_bindings}, qui impliquent la citation, ADR 0109). On rejoue ici ce même calcul, une
 * connexion à la fois, pour le DIRE — rien n'est ouvert ni refusé par cette lecture, et les règles du pare-feu du
 * locataire ({@code /firewall/rules}) n'y entrent pas.</p>
 *
 * <p>Trois lectures, quelle que soit la taille du locataire : ses projets, ses connexions, ses jobs ({@code scope =
 * user}). Droits : une connexion se lit avec {@code /project/read} sur son projet (comme
 * {@code GET /projects/{id}/connections}) ; un job n'est nommé qu'à qui le lit ({@code /job/read} sur lui ou son
 * projet, comme {@code GET /jobs}). Un membre sans affectation reçoit une liste vide.</p>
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

    /** Les flux, triés par nom de projet puis de connexion (l'ordre de l'écran). */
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
                // Le refus que le lancement rendrait (400 RUN_CONNECTION_INVALID) : dit, pas levé.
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

    /** Ordre des noms sans égard aux accents ni à la casse (« Énergie » avant « Météo »). */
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
        // ADR 0114, K2 (PR 3) : les KDC d'un realm déclaré (connexion lue pour un run : identité projetée).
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

    /** Les jobs qui citent ou lient cette connexion, par nom. */
    private static List<ConnectionEgressFlow.JobUse> uses(DataConnection connection, List<Job> jobs) {
        List<ConnectionEgressFlow.JobUse> uses = new ArrayList<>();
        for (Job job : jobs) {
            // Une connexion n'est citable que par un job de SON projet (RunConnections.select) : un id d'un autre
            // projet ne lui ouvre rien.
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

    /** Les connexions qu'un job nomme, citées ou liées. */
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
