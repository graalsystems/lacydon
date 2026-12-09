package graal.systems.system.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.Collection;

/** Le stockage de ce qui survit au pod d'un run (lots L3 et L4, ADR 0083 §4) : fin du journal, rapport d'exécution. */
public interface RunRetentionRepositoryAdapter {

    /** Range (ou remplace) la fin du journal du run. */
    Mono<Void> saveLog(Tenant tenant, String jobId, String runId, String content, boolean truncated, Instant at);

    /** La fin du journal conservée, vide s'il n'y en a pas. */
    Mono<String> findLog(Tenant tenant, String runId);

    /** Range (ou remplace) le rapport d'exécution (JSON) du run. */
    Mono<Void> saveReport(Tenant tenant, String jobId, String runId, String document, Instant at);

    /** Le rapport conservé (JSON), vide s'il n'y en a pas. */
    Mono<String> findReport(Tenant tenant, String runId);

    /** ADR 0111 : range (ou remplace, par nom et dimensions) les mesures du run, toutes datées de {@code at}. */
    Mono<Void> saveMeasures(Tenant tenant, String jobId, String runId, java.util.List<graal.systems.system.RunMeasure> measures, Instant at);

    /** Les mesures d'un run, par nom puis dimensions. */
    reactor.core.publisher.Flux<graal.systems.system.RunMeasure> findMeasures(Tenant tenant, String runId);

    /** Un point par run ({@code limit} au plus, les plus récents), du plus ancien au plus récent. {@code from}/{@code to} facultatifs. */
    reactor.core.publisher.Mono<graal.systems.system.RunMeasure.Series> findMeasureSeries(Tenant tenant, String jobId, String name,
                                                                                         Instant from, Instant to, int limit);

    /** Les noms de mesure connus du job, 500 au plus. */
    Mono<graal.systems.system.RunMeasure.Names> findMeasureNames(Tenant tenant, String jobId);

    /** Supprime les mesures rangées avant {@code before}, pour TOUS les locataires ; rend le nombre de lignes. */
    Mono<Long> purgeMeasuresBefore(Instant before);

    /** Supprime journal et rapport de tous les runs des jobs donnés ; rend le nombre de lignes. */
    Mono<Long> deleteForJobs(Tenant tenant, Collection<String> jobIds);

    /** Supprime journal et rapport d'un run ; rend le nombre de lignes. */
    Mono<Long> deleteForRun(Tenant tenant, String runId);

    /** Supprime journal et rapport de tous les runs du locataire ; rend le nombre de lignes. */
    Mono<Long> deleteForTenant(Tenant tenant);

    /** Supprime, pour TOUS les locataires, ce qui a été rangé avant {@code before} ; rend le nombre de lignes. */
    Mono<Long> purgeBefore(Instant before);
}
