// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.domain;

import graal.systems.core.Tenant;
import graal.systems.core.metrics.GraalMeter;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.LogCursor;
import graal.systems.system.LogEntry;
import graal.systems.system.PagedLogs;
import graal.systems.system.RunStatuses;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.adapter.JobRepositoryAdapter;
import graal.systems.system.adapter.JobSchedulerAdapter;
import graal.systems.system.adapter.RunLogArchiveAdapter;
import graal.systems.system.port.RunLogArchiveInputPort;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

/**
 * A run's log survives its pods: at the end of the run (RunEventWatcher, before the Spark and Flink
 * members are deleted) and on cancellation (before the cleanup), it is read to the end and stored
 * in the tenant's object storage. {@code GET …/logs} then reads it back by cursor, like the
 * live one; {@code GET …/logs/download} returns it whole.
 *
 * <p>Best effort: a tenant without object storage, an unreachable S3 or an unreadable log are
 * logged and prevent nothing. The cleanup of a run takes precedence over its log.
 */
@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class RunLogArchiver implements RunLogArchiveInputPort {

    /** Beyond that, the archive stops: a runaway log does not fill up object storage. */
    static final int MAX_ENTRIES = 500_000;
    /** Maximum lines returned per read of the archive. */
    static final int PAGE = 10_000;

    private final JobRepositoryAdapter jobRepositoryAdapter;
    private final JobSchedulerAdapter jobSchedulerAdapter;
    /** None when the project storage module is disabled: nothing is archived. */
    private final ObjectProvider<RunLogArchiveAdapter> archives;

    /** {@code graal.logs.archives{outcome}} ; optional. */
    private MeterRegistry meterRegistry = GraalMeter.noop();

    @Autowired(required = false)
    public void setMeterRegistry(MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
    }

    @Override
    public Mono<Void> archive(Tenant tenant, String jobId, String runId) {
        return this.jobRepositoryAdapter.findJobByJobId(tenant, jobId)
                .flatMap(job -> this.jobRepositoryAdapter.findRunByJobIdAndRunId(tenant, jobId, runId)
                        .flatMap(run -> archive(tenant, job, run)));
    }

    public Mono<Void> archive(Tenant tenant, Job job, JobRun run) {
        Optional<RunLogArchiveAdapter> archive = archiveFor(tenant);
        if (archive.isEmpty()) {
            log.debug("Run {}: no object storage for its log, nothing archived", run.getId());
            count("skipped");
            return Mono.empty();
        }
        return readLive(tenant, job, run)
                .flatMap(entries -> entries.isEmpty() ? Mono.<Void>fromRunnable(() -> count("empty"))
                        : archive.get().write(tenant, job.getProjectId(), run.getId(), entries)
                        .doOnSuccess(v -> {
                            count("archived");
                            log.info("Run {}/{}: log archived ({} lines)", job.getId(), run.getId(), entries.size());
                        }))
                .onErrorResume(e -> {
                    count("failed");
                    log.warn("Run {}/{}: log not archived ({})", job.getId(), run.getId(), e.getMessage());
                    return Mono.empty();
                });
    }

    private void count(String outcome) {
        GraalMeter.LOGS_ARCHIVES.counter(this.meterRegistry, outcome).increment();
    }

    /** A page of the archive from {@code cursor}; empty if the run has no archive. */
    public Mono<PagedLogs> page(Tenant tenant, Job job, JobRun run, String cursor) {
        Optional<RunLogArchiveAdapter> archive = archiveFor(tenant);
        if (archive.isEmpty()) {
            return Mono.empty();
        }
        LogCursor position;
        try {
            position = LogCursor.parse(cursor);
        } catch (RuntimeException e) {
            return Mono.error(StandardErrorCodes.INVALID_LOG_CURSOR.wrapAsException(e.getMessage()));
        }
        return archive.get().read(tenant, job.getProjectId(), run.getId())
                .onErrorResume(e -> {
                    log.warn("Run {}: unreadable log archive ({}), reading live", run.getId(), e.getMessage());
                    return Mono.empty();
                })
                .map(entries -> page(entries, position));
    }

    static PagedLogs page(List<LogEntry> entries, LogCursor position) {
        List<LogEntry> out = new ArrayList<>();
        Map<String, Instant> lastAt = new HashMap<>();
        Map<String, Integer> rank = new HashMap<>();
        for (LogEntry entry : entries) {
            String source = entry.getSource();
            int r = entry.getAt().equals(lastAt.get(source)) ? rank.get(source) + 1 : 0;
            lastAt.put(source, entry.getAt());
            rank.put(source, r);
            if (position.accepts(source, entry.getAt(), r)) {
                out.add(entry);
                if (out.size() >= PAGE) {
                    break;
                }
            }
        }
        PagedLogs logs = new PagedLogs();
        logs.setLogs(out);
        logs.setCursor(position.advance(out).encode());
        return logs;
    }

    /**
     * The whole log: the archive if there is one, otherwise what Kubernetes still keeps. A run that is NOT over is read live
     * first: its archive, if any, was written by a cancel that could not stop it.
     */
    public Mono<List<LogEntry>> fullLog(Tenant tenant, Job job, JobRun run) {
        Optional<RunLogArchiveAdapter> archive = archiveFor(tenant);
        Mono<List<LogEntry>> archived = archive.isEmpty() ? Mono.empty()
                : archive.get().read(tenant, job.getProjectId(), run.getId()).onErrorResume(e -> Mono.empty());
        Mono<List<LogEntry>> live = Mono.defer(() -> readLive(tenant, job, run));
        return RunStatuses.isTerminal(run.getStatus()) ? archived.switchIfEmpty(live)
                : live.flatMap(entries -> entries.isEmpty() ? archived.defaultIfEmpty(entries) : Mono.just(entries))
                        .onErrorResume(e -> archived.switchIfEmpty(Mono.error(e)));
    }

    /** Best effort, like the archive: an orphan archive costs space, not a run. */
    public Mono<Void> delete(Tenant tenant, Job job, JobRun run) {
        return archiveFor(tenant)
                .map(a -> a.delete(tenant, job.getProjectId(), run.getId())
                        .onErrorResume(e -> {
                            log.warn("Run {}: log archive not deleted ({})", run.getId(), e.getMessage());
                            return Mono.empty();
                        }))
                .orElse(Mono.empty());
    }

    /** Read from Kubernetes to the end, read after read (bounded per container), {@link #MAX_ENTRIES} at most. */
    Mono<List<LogEntry>> readLive(Tenant tenant, Job job, JobRun run) {
        AtomicInteger total = new AtomicInteger();
        return this.jobSchedulerAdapter.getLogs(tenant, job, run, null)
                .expand(page -> page.getLogs() == null || page.getLogs().isEmpty() || total.addAndGet(page.getLogs().size()) >= MAX_ENTRIES
                        ? Mono.empty()
                        : this.jobSchedulerAdapter.getLogs(tenant, job, run, page.getCursor()))
                .concatMapIterable(page -> page.getLogs() == null ? List.of() : page.getLogs())
                .take(MAX_ENTRIES)
                .collectList();
    }

    private Optional<RunLogArchiveAdapter> archiveFor(Tenant tenant) {
        return this.archives.orderedStream().filter(a -> a.isSupported(tenant)).findFirst();
    }
}
