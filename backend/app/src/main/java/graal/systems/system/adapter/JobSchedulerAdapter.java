package graal.systems.system.adapter;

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

import graal.systems.system.*;
import graal.systems.core.FirewallRule;
import graal.systems.core.Tenant;
import org.springframework.data.util.Pair;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;

public interface JobSchedulerAdapter {

    Mono<String> findRemoteStatusByJobAndRun(Tenant tenant, Job job, JobRun jobRun);

    Mono<JobRun> run(Tenant tenant, Job job, JobRun jobRun, List<FirewallRule> firewallRules);

    Mono<Map<String, Object>> scheduleInfo(Tenant tenant, Job job);

    /**
     * Le ménage Kubernetes d'un projet qu'on supprime : ses {@code runs} disent où ses runs ont tourné (infrastructures,
     * devices ; {@link JobRepositoryAdapter#findRunTargetsByProject}). Une cible injoignable n'empêche pas la suppression :
     * ses objets restants sont nommés au journal (2026-11-25).
     */
    Mono<Void> cleanForProject(Tenant tenant, Project project, List<JobRun> runs);

    /**
     * Le ménage Kubernetes d'un job qu'on supprime : ses {@code runs} disent où il a tourné (infrastructures, devices).
     * Une cible injoignable n'empêche pas la suppression : ses objets restants sont nommés au journal.
     */
    Mono<Void> cleanForJob(Tenant tenant, Job job, List<JobRun> runs);

    Mono<Void> cleanForRun(Tenant tenant, Job job, JobRun jobRun);

    Mono<Void> prepareTarget(Tenant tenant);

    /**
     * L'action {@code clean-tenant} : les objets du locataire dont le job ou le run est inconnu en base, en UN passage.
     * Les objets récents ne sont jamais visés (revue sécurité de K4, 2026-11-25 : la ligne d'un run n'est visible qu'au
     * commit, après la création de ses objets).
     */
    default Mono<Void> cleanTarget(Tenant tenant) {
        return cleanTarget(tenant, candidate -> true);
    }

    /**
     * Le même ménage, chaque suppression soumise à {@code confirmed} : la clé d'un candidat (locataire, namespace, job,
     * run ou {@code *}) ; faux = laissé à ce passage. Le ménage PÉRIODIQUE n'y supprime que ce qu'il a déjà vu inconnu au
     * passage précédent ({@code OrphanRunObjectsSweeper}).
     */
    Mono<Void> cleanTarget(Tenant tenant, java.util.function.Predicate<String> confirmed);

    Mono<Void> updateStatus(Tenant tenant);

    Mono<Job> prepareJob(Tenant tenant, Job job);

    Mono<PagedLogs> getLogs(Tenant tenant, Job job, JobRun jobRun, String cursor);

    Flux<String> getFiles(Tenant tenant, Job job, JobRun jobRun);

    Mono<Pair<String, byte[]>> getFile(Tenant tenant, Job job, JobRun jobRun, String filename);

    Mono<Services> findServicesByInfrastructure(Infrastructure infrastructure);
}
