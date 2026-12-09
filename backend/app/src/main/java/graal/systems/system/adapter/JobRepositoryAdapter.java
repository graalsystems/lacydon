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
import graal.systems.core.Tenant;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.Collection;
import java.util.Optional;

public interface JobRepositoryAdapter {

    Mono<Job> createJob(Tenant tenant, Project project, Job job);

    Mono<Job> updateJob(Tenant tenant, Job job);

    Mono<Void> deleteJob(Tenant tenant, Job job);

    Flux<Job> findJobsWithUserScope(Tenant tenant, Optional<String> type);

    Mono<Page<Job>> findJobsWithUserScope(Tenant tenant, Optional<String> type, Pageable pageRequest);

    Mono<Job> findJobByJobId(Tenant tenant, String jobId);

    /** Les jobs {@code user} d'un projet portant ce nom (lot L6, apply par nom) : zéro, un, ou plusieurs (ambigu). */
    Flux<Job> findUserJobsByProjectAndName(Tenant tenant, String projectId, String name);

    /** Les jobs {@code system} d'un projet portant ce nom (le job du test des connexions, ADR 0071 addendum) ; vide par défaut. */
    default Flux<Job> findSystemJobsByProjectAndName(Tenant tenant, String projectId, String name) {
        return Flux.empty();
    }

    Mono<JobRun> createRunForJob(Tenant tenant, Job job, JobRun jobRun);

    Mono<JobRun> updateRun(Tenant tenant, Job job, JobRun jobRun);

    /** Comme {@link #updateRun}, mais zéro ligne écrite lève NothingWrittenException (RUN_NOT_FOUND) : le PATCH de l'API (dette 29). */
    Mono<JobRun> updateExistingRun(Tenant tenant, Job job, JobRun jobRun);

    /**
     * Pose le statut d'un run pour un événement (ADR 0085, revue sécurité du 2026-10-19), en UNE
     * instruction conditionnelle : la ligne n'est écrite que si le run n'est pas encore FINI et que son
     * statut n'est pas un statut terminal AUTRE que celui posé. {@code finishing} (événement
     * {@code complete}, {@code failed}, {@code killed}) marque le run fini. Rend {@code true} si la ligne a
     * été écrite : seul ce gagnant déclenche les effets (résultats, usage, notifications, déclencheurs),
     * même à deux répliques et même si un device rejoue sa fin.
     */
    Mono<Boolean> transitionRun(Tenant tenant, Job job, JobRun jobRun, boolean finishing);

    Flux<JobRun> findRunsByJobId(Tenant tenant, Job job);

    /**
     * Où les runs du job ont tourné : les couples ({@code infrastructure_id}, {@code device_id}) DISTINCTS, rendus en
     * {@link JobRun} réduits à ces deux champs (2026-11-25 : le ménage d'un job supprimé ne lit plus tous ses runs).
     * Par défaut, tous les runs (adaptateurs de test).
     */
    default Flux<JobRun> findRunTargetsByJobId(Tenant tenant, Job job) {
        return findRunsByJobId(tenant, job);
    }

    /**
     * Où les runs du PROJET ont tourné (2026-11-25, ménage d'un projet supprimé) : les couples ({@code infrastructure_id},
     * {@code device_id}) DISTINCTS de {@code s_system.run}, bornés au locataire et au projet, en {@link JobRun} réduits à
     * ces deux champs. Par défaut (adaptateurs de test) : un run sans cible, soit le balayage de toutes, bornées.
     */
    default Flux<JobRun> findRunTargetsByProject(Tenant tenant, graal.systems.system.Project project) {
        return Flux.just(new JobRun());
    }

    Mono<JobRun> findRunByJobIdAndRunId(Tenant tenant, String jobId, String runId);

    Mono<Void> deleteRunForJob(Tenant tenant, Job job, JobRun jobRun);

    default Flux<RunWithJob> findLatestRunsWithUserScope(Tenant tenant, Integer number, Optional<String> status) {
        return findLatestRunsWithUserScope(tenant, number, status, Optional.empty());
    }

    /** {@code externalRef} : seulement les runs lancés avec cette référence externe. */
    Flux<RunWithJob> findLatestRunsWithUserScope(Tenant tenant, Integer number, Optional<String> status, Optional<String> externalRef);

    Mono<RunStats> getStatsByJobId(Tenant tenant, String jobId);

    Mono<RunStats> getStatsByProject(Tenant tenant, Project project);

    Mono<Page<Job>> findJobsWithUserScopeByProject(Tenant tenant, Project project, Optional<String> type, Pageable pageRequest);

    Mono<Void> deleteRunForProject(Tenant tenant, Project project);

    Mono<Void> deleteJobForProject(Tenant tenant, Project project);

    /** Les identifiants des jobs du projet : de quoi retirer leurs affectations avant de les supprimer. */
    Flux<String> findJobIdsForProject(Tenant tenant, Project project);

    Mono<Void> deleteRunForJob(Tenant tenant, Job job);

    /**
     * Les runs du locataire lancés sur une INFRASTRUCTURE (pas sur un device) dont le statut est dans
     * {@code statuses}, chacun avec son job — tous scopes confondus (un run d'étape de workflow
     * consomme autant qu'un autre). Base des quotas de ressources des runs (SEC-12).
     */
    /**
     * Sérialise les lancements de runs d'UN locataire jusqu'à la fin de la transaction courante
     * (SEC-12) : {@code pg_advisory_xact_lock}. Pris avant de compter les runs en cours, il couvre le
     * contrôle des quotas ET l'écriture du run : deux lancements simultanés ne prennent plus ensemble
     * le dernier créneau. Sans transaction englobante, le verrou tombe aussitôt : l'appelant doit en
     * avoir une ({@code JobManager#createRunForJob} est {@code @Transactional}).
     */
    Mono<Void> lockRunLaunches(Tenant tenant);

    /**
     * Les runs du locataire dont {@code owner} est le propriétaire (le principal qui les a lancés : un jeton machine ne
     * lance que sous son propre nom, {@code JobManager#checkClientOwner}) créés depuis {@code since}, chacun avec son
     * job, plus récents en premier. Base des garde-fous de calcul d'une politique d'agent (runs simultanés, dépense du
     * jour).
     */
    Flux<RunWithJob> findRunsByOwnerSince(Tenant tenant, String owner, java.time.Instant since);

    /**
     * Revue sécurité de K2/K4 (2026-11-25, mineur 1) : le verrou « un seul test de connexion en vol » de {@code key}
     * (identité Kerberos ou connexion, {@code ConnectionTestRuns#lockKey}) dans le locataire, SANS attente
     * ({@code pg_try_advisory_xact_lock}) : vrai s'il est pris, faux si une autre transaction — une autre réplique — le
     * tient. Tenu jusqu'à la fin de la transaction courante, qui doit couvrir le contrôle des runs en cours ET l'écriture
     * du run ({@code ConnectionTestRunManager}). Hors PostgreSQL : vrai.
     */
    Mono<Boolean> tryLockConnectionTest(Tenant tenant, String key);

    Flux<RunWithJob> findRunsOnInfrastructuresByStatuses(Tenant tenant, Collection<String> statuses);

    default Flux<RunWithJob> findLatestRunsByProjectWithUserScope(Tenant tenant, Project project, Integer number, Optional<String> status) {
        return findLatestRunsByProjectWithUserScope(tenant, project, number, status, Optional.empty());
    }

    Flux<RunWithJob> findLatestRunsByProjectWithUserScope(Tenant tenant, Project project, Integer number, Optional<String> status, Optional<String> externalRef);
}
