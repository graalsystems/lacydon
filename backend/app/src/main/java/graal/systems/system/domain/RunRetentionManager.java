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
import graal.systems.core.date.InstantFactory;
import graal.systems.system.JobRun;
import graal.systems.system.LogEntry;
import graal.systems.system.PagedLogs;
import graal.systems.system.RunMeasure;
import graal.systems.system.RunMeasures;
import graal.systems.system.RunReport;
import graal.systems.system.adapter.RunRetentionRepositoryAdapter;
import graal.systems.system.port.RunRetentionManagerInputPort;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * L'exploitation d'un run qui survit à son pod (lots L3 et L4, ADR 0083 §4) : EN BASE, pas dans le bucket
 * du locataire — la base suffit à ce volume, la purge et les droits restent en un seul endroit.
 *
 * <ul>
 *   <li><strong>Journal</strong> : la fin du journal du conteneur principal, {@code graal.system.run-retention.log-max-bytes}
 *       octets au plus (1 Mio par défaut) ; au-delà, le DÉBUT est retiré et une ligne explicite le signale
 *       ({@link #TRUNCATED_NOTICE}). Pour un run de workflow, chaque étape est un run de job : rien de spécial.</li>
 *   <li><strong>Rapport</strong> : le rapport d'exécution déclaré par le run ({@code GRAAL_RUN_REPORT},
 *       {@link RunReport}), borné à {@value #MAX_REPORT_BYTES} octets.</li>
 *   <li><strong>Purge</strong> : {@code graal.system.run-retention.days} (30) ; voir {@code RunRetentionSweeper}.</li>
 * </ul>
 *
 * <p><strong>Sensibilité</strong> : un journal peut contenir une ligne de données. La lecture exige le droit
 * qu'exige déjà {@code GET .../logs} (lecture du job et du run, vérifiée par la route AVANT d'arriver ici) ;
 * la copie hérite du chiffrement de la base.</p>
 */
@Slf4j
@Service
public class RunRetentionManager implements RunRetentionManagerInputPort {

    public static final int DEFAULT_LOG_MAX_BYTES = 1_048_576;
    public static final int DEFAULT_DAYS = 30;
    public static final int DEFAULT_MEASURES_DAYS = 400;
    static final int MAX_REPORT_BYTES = 1_048_576;
    /** Réserve pour la ligne de troncature, de sorte que le total reste sous le plafond. */
    static final int NOTICE_RESERVE = 256;
    static final String TRUNCATED_NOTICE = "[graal] début du journal tronqué : %d octets omis, seuls les %d derniers octets sont conservés";

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private final RunRetentionRepositoryAdapter repository;
    private final InstantFactory instantFactory;
    private final int logMaxBytes;
    private final int days;
    /** ADR 0111 : les mesures vivent plus longtemps que le journal (400 jours), pour la courbe d'un job sur l'année. */
    @Value("${graal.system.run-retention.measures-days:400}")
    private int measuresDays = DEFAULT_MEASURES_DAYS;

    @Autowired
    public RunRetentionManager(RunRetentionRepositoryAdapter repository, InstantFactory instantFactory,
                               @Value("${graal.system.run-retention.log-max-bytes:1048576}") int logMaxBytes,
                               @Value("${graal.system.run-retention.days:30}") int days) {
        this.repository = repository;
        this.instantFactory = instantFactory;
        this.logMaxBytes = Math.max(logMaxBytes, NOTICE_RESERVE * 2);
        this.days = days;
    }

    /** La durée de conservation ; {@code 0} ou moins coupe la purge (rien n'est supprimé). */
    public Duration retention() {
        return Duration.ofDays(Math.max(days, 0));
    }

    /** Le journal tel qu'il sera rangé : sa fin sous {@code maxBytes} octets (UTF-8), début tronqué signalé. */
    public static Truncated truncate(String log, int maxBytes) {
        byte[] bytes = log.getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= maxBytes) {
            return new Truncated(log, false);
        }
        int budget = maxBytes - NOTICE_RESERVE;
        int start = bytes.length - budget;
        // ne pas couper un caractère UTF-8 en deux : avancer jusqu'à un octet de début de caractère
        while (start < bytes.length && (bytes[start] & 0xC0) == 0x80) {
            start++;
        }
        String tail = new String(bytes, start, bytes.length - start, StandardCharsets.UTF_8);
        // commencer sur une ligne entière (la première est coupée, sauf si c'est la seule)
        int newline = tail.indexOf('\n');
        if (newline >= 0 && newline < tail.length() - 1) {
            tail = tail.substring(newline + 1);
        }
        int kept = tail.getBytes(StandardCharsets.UTF_8).length;
        String notice = TRUNCATED_NOTICE.formatted(bytes.length - kept, kept);
        return new Truncated(notice + "\n" + tail, true);
    }

    /** Le journal conservé et si son début a été retiré. */
    public record Truncated(String content, boolean truncated) {
    }

    @Override
    public Mono<Void> record(Tenant tenant, JobRun run, String journal, Map<String, Object> report) {
        Instant now = this.instantFactory.now();
        Mono<Void> logDone = Mono.empty();
        if (StringUtils.isNotEmpty(journal)) {
            Truncated kept = truncate(journal, this.logMaxBytes);
            logDone = this.repository.saveLog(tenant, run.getJobId(), run.getId(), kept.content(), kept.truncated(), now)
                    .onErrorResume(t -> {
                        log.error("Can not keep the log of run {}", run.getId(), t);
                        return Mono.empty();
                    });
        }
        Mono<Void> reportDone = Mono.empty();
        if (RunReport.isDocument(report)) {
            try {
                String document = MAPPER.writeValueAsString(report);
                if (document.getBytes(StandardCharsets.UTF_8).length <= MAX_REPORT_BYTES) {
                    reportDone = this.repository.saveReport(tenant, run.getJobId(), run.getId(), document, now)
                            .onErrorResume(t -> {
                                log.error("Can not keep the report of run {}", run.getId(), t);
                                return Mono.empty();
                            });
                } else {
                    log.warn("Rapport du run {} ignoré : plus de {} octets", run.getId(), MAX_REPORT_BYTES);
                }
            } catch (JacksonException e) {
                log.warn("Rapport du run {} ignoré : {}", run.getId(), e.getOriginalMessage());
            }
        }
        return logDone.then(reportDone);
    }

    @Override
    public Mono<PagedLogs> findLogs(Tenant tenant, JobRun run) {
        return this.repository.findLog(tenant, run.getId()).map(content -> toPagedLogs(content, run.getCreated()));
    }

    /** Les lignes conservées au format de l'API ; une ligne sans horodatage prend celui de la précédente. */
    static PagedLogs toPagedLogs(String content, Instant fallback) {
        List<LogEntry> entries = new ArrayList<>();
        Instant last = fallback == null ? Instant.EPOCH : fallback;
        for (String line : content.split("\r?\n")) {
            if (line.isEmpty()) {
                continue;
            }
            LogEntry entry = new LogEntry();
            int space = line.indexOf(' ');
            Instant at = null;
            if (space > 0) {
                try {
                    at = Instant.parse(line.substring(0, space));
                } catch (RuntimeException e) {
                    at = null;
                }
            }
            if (at != null) {
                last = at;
                entry.setMessage(line.substring(space + 1));
            } else {
                entry.setMessage(line);
            }
            entry.setAt(last);
            entry.setSource("main");
            entry.setLevel("info");
            entries.add(entry);
        }
        PagedLogs paged = new PagedLogs();
        paged.setLogs(entries);
        if (!entries.isEmpty()) {
            paged.setCursor(Base64.getEncoder().encodeToString(DateTimeFormatter.ISO_DATE_TIME
                    .format(entries.get(entries.size() - 1).getAt().atOffset(ZoneOffset.UTC)).getBytes(StandardCharsets.UTF_8)));
        }
        return paged;
    }

    @Override
    public Mono<RunReport> findReport(Tenant tenant, JobRun run) {
        return this.repository.findReport(tenant, run.getId())
                .map(document -> RunReport.parse(run.getId(), document))
                .defaultIfEmpty(RunReport.empty(run.getId()));
    }

    @Override
    public Mono<Void> recordMeasures(Tenant tenant, JobRun run, List<RunMeasure> measures, Instant at) {
        if (measures == null || measures.isEmpty()) {
            return Mono.empty();
        }
        return this.repository.saveMeasures(tenant, run.getJobId(), run.getId(), measures, at == null ? this.instantFactory.now() : at)
                .onErrorResume(t -> {
                    log.error("Can not keep the measures of run {}", run.getId(), t);
                    return Mono.empty();
                });
    }

    @Override
    public Mono<RunMeasure.OfRun> findRunMeasures(Tenant tenant, JobRun run) {
        return this.repository.findMeasures(tenant, run.getId()).collectList().map(list -> {
            RunMeasure.OfRun of = new RunMeasure.OfRun();
            of.setRunId(run.getId());
            of.setMeasures(list);
            return of;
        });
    }

    @Override
    public Mono<RunMeasure.Series> findMeasureSeries(Tenant tenant, String jobId, String name, Instant from, Instant to) {
        return this.repository.findMeasureSeries(tenant, jobId, name, from, to, RunMeasures.MAX_SERIES);
    }

    @Override
    public Mono<RunMeasure.Names> findMeasureNames(Tenant tenant, String jobId) {
        return this.repository.findMeasureNames(tenant, jobId);
    }

    @Override
    public Mono<Void> forgetJob(Tenant tenant, String jobId) {
        return forgetJobs(tenant, List.of(jobId));
    }

    @Override
    public Mono<Void> forgetJobs(Tenant tenant, Collection<String> jobIds) {
        return quiet("jobs " + jobIds, this.repository.deleteForJobs(tenant, jobIds));
    }

    @Override
    public Mono<Void> forgetRun(Tenant tenant, String runId) {
        return quiet("run " + runId, this.repository.deleteForRun(tenant, runId));
    }

    @Override
    public Mono<Void> forgetTenant(Tenant tenant) {
        return quiet("tenant " + tenant.getId(), this.repository.deleteForTenant(tenant));
    }

    /** Meilleur effort : une suppression de ressource n'échoue pas parce que sa copie conservée n'a pas pu partir (la purge à 30 jours la reprendra pour un job ou un run). */
    private Mono<Void> quiet(String what, Mono<Long> deletion) {
        return deletion.doOnNext(n -> log.debug("Retained logs and reports of {} forgotten: {} rows", what, n))
                .onErrorResume(t -> {
                    log.error("Can not forget the retained logs and reports of {}", what, t);
                    return Mono.empty();
                })
                .then();
    }

    @Override
    public Mono<Long> purgeExpired() {
        Duration retention = retention();
        if (retention.isZero()) {
            return Mono.just(0L);
        }
        Mono<Long> measures = this.measuresDays > 0
                ? this.repository.purgeMeasuresBefore(this.instantFactory.now().minus(Duration.ofDays(this.measuresDays)))
                .defaultIfEmpty(0L)
                .onErrorResume(t -> {
                    log.error("Can not purge the run measures", t);
                    return Mono.just(0L);
                })
                : Mono.just(0L);
        return this.repository.purgeBefore(this.instantFactory.now().minus(retention)).flatMap(n -> measures.map(m -> n + m));
    }
}
