package graal.systems.system.port;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.system.JobRun;
import graal.systems.system.PagedLogs;
import graal.systems.system.RunReport;
import reactor.core.publisher.Mono;

import java.util.Collection;
import java.util.Map;

/**
 * Ce qui survit au pod d'un run (lots L3 et L4, ADR 0083 §4) : la fin du journal et le rapport d'exécution,
 * rangés en base à la fin du run, servis par les routes existantes de run, purgés à 30 jours.
 */
public interface RunRetentionManagerInputPort {

    /** Clés, dans les métadonnées de l'événement de fin, de ce que {@code RunEventWatcher} a relu (retirées avant le rangement de l'événement). */
    String LOG = "retained_log";
    String REPORT = "retained_report";

    /** Range ce que le run a laissé ({@code log} ou {@code report} peuvent être {@code null}) ; plateforme seulement (événement de fin). */
    Mono<Void> record(Tenant tenant, JobRun run, String log, Map<String, Object> report);

    /**
     * La fin du journal conservée, au format de {@code GET .../logs}. Vide s'il n'y en a pas.
     * AUCUN contrôle de droit ici : l'appelant (la route {@code getLogs}) a déjà lu le job et le run.
     */
    Mono<PagedLogs> findLogs(Tenant tenant, JobRun run);

    /** Le rapport d'exécution du run (listes vides si le run n'en a pas déclaré) ; même remarque sur le droit. */
    Mono<RunReport> findReport(Tenant tenant, JobRun run);

    /**
     * ADR 0111 : range les mesures du run (posées par la plateforme et déclarées par le run), à la fin GARDÉE du run.
     * Plateforme seulement (événement de fin).
     */
    Mono<Void> recordMeasures(Tenant tenant, JobRun run, java.util.List<graal.systems.system.RunMeasure> measures, java.time.Instant at);

    /** Les mesures d'un run (liste vide s'il n'en a pas) ; AUCUN contrôle de droit ici, la route a déjà lu le job. */
    Mono<graal.systems.system.RunMeasure.OfRun> findRunMeasures(Tenant tenant, JobRun run);

    /** La série d'une mesure sur un job : un point par run, 500 au plus ; même remarque sur le droit. */
    Mono<graal.systems.system.RunMeasure.Series> findMeasureSeries(Tenant tenant, String jobId, String name, java.time.Instant from, java.time.Instant to);

    /** Les noms de mesure connus d'un job ; même remarque sur le droit. */
    Mono<graal.systems.system.RunMeasure.Names> findMeasureNames(Tenant tenant, String jobId);

    /** Oublie ce que les runs du job ont laissé (suppression du job). Meilleur effort : un échec est journalisé, la suppression continue. */
    Mono<Void> forgetJob(Tenant tenant, String jobId);

    /** Idem pour plusieurs jobs (suppression d'un projet). */
    Mono<Void> forgetJobs(Tenant tenant, Collection<String> jobIds);

    /** Oublie ce que UN run a laissé (suppression du run). */
    Mono<Void> forgetRun(Tenant tenant, String runId);

    /** Oublie tout ce que le locataire a laissé (suppression du locataire). */
    Mono<Void> forgetTenant(Tenant tenant);

    /** Purge ce qui a plus que la durée de conservation ; le nombre de lignes supprimées. */
    Mono<Long> purgeExpired();
}
