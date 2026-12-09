// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.domain;

import graal.systems.core.Tenant;
import graal.systems.core.metrics.GraalMeter;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.LogCursor;
import graal.systems.system.LogEntry;
import graal.systems.system.PagedLogs;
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
 * Le journal d'un run survit à ses pods : à la fin du run (RunEventWatcher, avant la suppression
 * des membres Spark et Flink) et à l'annulation (avant le ménage), il est lu jusqu'au bout et rangé
 * dans le stockage objet du locataire. {@code GET …/logs} le relit ensuite par curseur, comme le
 * direct ; {@code GET …/logs/download} le rend en entier.
 *
 * <p>Au mieux : un locataire sans stockage objet, un S3 injoignable ou un journal illisible sont
 * journalisés et n'empêchent rien. Le ménage d'un run passe avant son journal.
 */
@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class RunLogArchiver implements RunLogArchiveInputPort {

    /** Au-delà, l'archive s'arrête : un journal fou ne remplit pas le stockage objet. */
    static final int MAX_ENTRIES = 500_000;
    /** Lignes rendues au plus par lecture de l'archive. */
    static final int PAGE = 10_000;

    private final JobRepositoryAdapter jobRepositoryAdapter;
    private final JobSchedulerAdapter jobSchedulerAdapter;
    /** Aucun quand le module de stockage des projets est coupé : rien n'est archivé. */
    private final ObjectProvider<RunLogArchiveAdapter> archives;

    /** {@code graal.logs.archives{outcome}} ; facultatif. */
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
            log.debug("Run {} : pas de stockage objet pour son journal, rien d'archivé", run.getId());
            count("skipped");
            return Mono.empty();
        }
        return readLive(tenant, job, run)
                .flatMap(entries -> entries.isEmpty() ? Mono.<Void>fromRunnable(() -> count("empty"))
                        : archive.get().write(tenant, job.getProjectId(), run.getId(), entries)
                        .doOnSuccess(v -> {
                            count("archived");
                            log.info("Run {}/{} : journal archivé ({} lignes)", job.getId(), run.getId(), entries.size());
                        }))
                .onErrorResume(e -> {
                    count("failed");
                    log.warn("Run {}/{} : journal non archivé ({})", job.getId(), run.getId(), e.getMessage());
                    return Mono.empty();
                });
    }

    private void count(String outcome) {
        GraalMeter.LOGS_ARCHIVES.counter(this.meterRegistry, outcome).increment();
    }

    /** Une page de l'archive depuis {@code cursor} ; vide si le run n'a pas d'archive. */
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
                    log.warn("Run {} : archive du journal illisible ({}), lecture en direct", run.getId(), e.getMessage());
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

    /** Le journal entier : l'archive s'il y en a une, sinon ce que Kubernetes garde encore. */
    public Mono<List<LogEntry>> fullLog(Tenant tenant, Job job, JobRun run) {
        Optional<RunLogArchiveAdapter> archive = archiveFor(tenant);
        Mono<List<LogEntry>> archived = archive.isEmpty() ? Mono.empty()
                : archive.get().read(tenant, job.getProjectId(), run.getId()).onErrorResume(e -> Mono.empty());
        return archived.switchIfEmpty(Mono.defer(() -> readLive(tenant, job, run)));
    }

    /** Au mieux, comme l'archive : une archive orpheline coûte de la place, pas un run. */
    public Mono<Void> delete(Tenant tenant, Job job, JobRun run) {
        return archiveFor(tenant)
                .map(a -> a.delete(tenant, job.getProjectId(), run.getId())
                        .onErrorResume(e -> {
                            log.warn("Run {} : archive du journal non supprimée ({})", run.getId(), e.getMessage());
                            return Mono.empty();
                        }))
                .orElse(Mono.empty());
    }

    /** Lu depuis Kubernetes jusqu'au bout, lecture après lecture (bornée par conteneur), {@link #MAX_ENTRIES} au plus. */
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
