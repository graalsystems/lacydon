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
 * The operational data of a run that survives its pod (lots L3 and L4, ADR 0083 §4): IN THE DATABASE, not in the
 * tenant's bucket — the database is enough at this volume, purging and permissions stay in one place.
 *
 * <ul>
 *   <li><strong>Log</strong>: the end of the main container's log, {@code
 *     graal.system.run-retention.log-max-bytes}
 *       bytes at most (1 MiB by default); beyond that, the BEGINNING is removed and an explicit line says so
 *       ({@link #TRUNCATED_NOTICE}). For a workflow run, each step is a job run: nothing special.</li>
 *   <li><strong>Report</strong>: the execution report declared by the run ({@code GRAAL_RUN_REPORT},
 *       {@link RunReport}), bounded to {@value #MAX_REPORT_BYTES} bytes.</li>
 *   <li><strong>Purge</strong>: {@code graal.system.run-retention.days} (30); see {@code
 *     RunRetentionSweeper}.</li>
 * </ul>
 *
 * <p><strong>Sensitivity</strong>: a log may contain a line of data. Reading requires the permission
 * already required by {@code GET .../logs} (read on the job and the run, checked by the route BEFORE getting
 * here);
 * the copy inherits the database encryption.</p>
 */
@Slf4j
@Service
public class RunRetentionManager implements RunRetentionManagerInputPort {

    public static final int DEFAULT_LOG_MAX_BYTES = 1_048_576;
    public static final int DEFAULT_DAYS = 30;
    public static final int DEFAULT_MEASURES_DAYS = 400;
    static final int MAX_REPORT_BYTES = 1_048_576;
    /** Room kept for the truncation line, so that the total stays under the ceiling. */
    static final int NOTICE_RESERVE = 256;
    static final String TRUNCATED_NOTICE = "[graal] start of the log truncated: %d bytes omitted, only the last %d bytes are kept";

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private final RunRetentionRepositoryAdapter repository;
    private final InstantFactory instantFactory;
    private final int logMaxBytes;
    private final int days;
    /** ADR 0111: measurements live longer than the log (400 days), for a job's curve over the year. */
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

    /** The retention period; {@code 0} or less disables the purge (nothing is deleted). */
    public Duration retention() {
        return Duration.ofDays(Math.max(days, 0));
    }

    /** The log as it will be stored: its end within {@code maxBytes} bytes (UTF-8), truncated beginning flagged. */
    public static Truncated truncate(String log, int maxBytes) {
        byte[] bytes = log.getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= maxBytes) {
            return new Truncated(log, false);
        }
        int budget = maxBytes - NOTICE_RESERVE;
        int start = bytes.length - budget;
        // do not cut a UTF-8 character in two: move forward to a character start byte
        while (start < bytes.length && (bytes[start] & 0xC0) == 0x80) {
            start++;
        }
        String tail = new String(bytes, start, bytes.length - start, StandardCharsets.UTF_8);
        // start on a whole line (the first one is cut, unless it is the only one)
        int newline = tail.indexOf('\n');
        if (newline >= 0 && newline < tail.length() - 1) {
            tail = tail.substring(newline + 1);
        }
        int kept = tail.getBytes(StandardCharsets.UTF_8).length;
        String notice = TRUNCATED_NOTICE.formatted(bytes.length - kept, kept);
        return new Truncated(notice + "\n" + tail, true);
    }

    /** The retained log and whether its beginning was removed. */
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
                    log.warn("Report of run {} ignored: more than {} bytes", run.getId(), MAX_REPORT_BYTES);
                }
            } catch (JacksonException e) {
                log.warn("Report of run {} ignored: {}", run.getId(), e.getOriginalMessage());
            }
        }
        return logDone.then(reportDone);
    }

    @Override
    public Mono<PagedLogs> findLogs(Tenant tenant, JobRun run) {
        return this.repository.findLog(tenant, run.getId()).map(content -> toPagedLogs(content, run.getCreated()));
    }

    /** The retained lines in API format; a line without a timestamp takes that of the previous one. */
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

    /**
     * Best effort: deleting a resource does not fail because its retained copy could not be removed (the 30-day purge
     * will take it for a job or a run).
     */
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
