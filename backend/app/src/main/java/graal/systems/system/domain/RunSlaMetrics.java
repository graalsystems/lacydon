package graal.systems.system.domain;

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

import graal.systems.app.modules.RuntimeCondition;
import graal.systems.system.adapter.SlaRepositoryAdapter;
import graal.systems.system.adapter.SlaRepositoryAdapter.LastSuccess;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.MultiGauge;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.Timer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The run metrics exposed on the existing actuator ({@code /actuator/prometheus}, lot L5, 2026-10-21):
 * <ul>
 *   <li>{@code graal_run_duration_seconds} (timer): duration of finished runs (creation → end), on each
 *   end event processed by THIS replica;</li>
 *   <li>{@code graal_run_last_success_timestamp_seconds} (gauge): Unix timestamp of the last success of
 *   each job, read back from the database every {@code refresh} by each replica (a gauge is read on the
 *   replica that answers the scrape).</li>
 * </ul>
 *
 * <p><b>Bounded cardinality.</b> Labels {@code tenant}, {@code project}, {@code job} (ids,
 * never a free name): one series per job. At most {@code graal.metrics.runs.max-series} (500 by
 * default) distinct series are created; beyond that, a new job is accumulated in the single series
 * {@code tenant="_other",project="_other",job="_other"}. For the gauge, only the {@code max-series}
 * most recently successful jobs are exposed. Total: at most {@code max-series + 1} series per
 * metric and per replica. {@code graal.metrics.runs.enabled=false} removes everything.</p>
 */
@Slf4j
@Service
@RuntimeCondition(name = "graal.metrics.runs.enabled", matchIfMissing = true)
public class RunSlaMetrics implements SmartLifecycle {

    static final String DURATION = "graal.run.duration";
    static final String LAST_SUCCESS = "graal.run.last.success.timestamp.seconds";
    static final String OTHER = "_other";

    private final MeterRegistry registry;
    private final SlaRepositoryAdapter slas;
    private final int maxSeries;
    private final Duration refresh;
    private final MultiGauge lastSuccess;
    private final Set<String> seen = ConcurrentHashMap.newKeySet();
    private volatile Disposable loop;

    @Autowired
    public RunSlaMetrics(@Lazy MeterRegistry registry, @Lazy SlaRepositoryAdapter slas,
                      @Value("${graal.metrics.runs.max-series:500}") int maxSeries,
                      @Value("${graal.metrics.runs.refresh:PT1M}") Duration refresh) {
        this.registry = registry;
        this.slas = slas;
        this.maxSeries = Math.max(1, maxSeries);
        this.refresh = refresh;
        this.lastSuccess = MultiGauge.builder(LAST_SUCCESS)
                .description("Unix timestamp of the job's last success")
                .register(registry);
    }

    private static boolean terminal(String status) {
        if (status == null) {
            return false;
        }
        String s = status.toLowerCase(Locale.ROOT);
        return s.equals("complete") || s.equals("failed") || s.equals("killed");
    }

    private Tags tagsFor(String tenantId, String projectId, String jobId) {
        String key = tenantId + "/" + projectId + "/" + jobId;
        if (!this.seen.contains(key)) {
            synchronized (this.seen) {
                if (this.seen.size() >= this.maxSeries) {
                    return Tags.of("tenant", OTHER, "project", OTHER, "job", OTHER);
                }
                this.seen.add(key);
            }
        }
        return Tags.of("tenant", String.valueOf(tenantId), "project", String.valueOf(projectId), "job", String.valueOf(jobId));
    }

    /** At the end of a run: the duration between creation and end. No effect for a non-terminal status. */
    public void recordRun(String tenantId, String projectId, String jobId, String status, Instant created, Instant finished) {
        if (!terminal(status) || created == null || finished == null) {
            return;
        }
        try {
            Duration d = Duration.between(created, finished);
            Timer.builder(DURATION)
                    .description("Duration of finished runs")
                    .tags(tagsFor(tenantId, projectId, jobId))
                    .register(this.registry)
                    .record(d.isNegative() ? Duration.ZERO : d);
        } catch (RuntimeException e) {
            // A metric must never make the processing of a run event fail.
            log.warn("run duration metric not recorded: {}", e.toString());
        }
    }

    /** Replaces the gauge series with the last successes read back; vanished jobs drop out. */
    void publish(List<LastSuccess> rows) {
        this.lastSuccess.register(rows.stream()
                .map(r -> MultiGauge.Row.of(tagsFor(r.tenantId(), r.projectId(), r.jobId()), (double) r.at().getEpochSecond()))
                .toList(), true);
    }

    Mono<Void> refreshNow() {
        return this.slas.findLastSuccessByJob(this.maxSeries).collectList().doOnNext(this::publish).then();
    }

    @Override
    public void start() {
        if (this.refresh == null || this.refresh.isZero() || this.refresh.isNegative()) {
            return;
        }
        this.loop = Flux.interval(Duration.ZERO, this.refresh, Schedulers.boundedElastic())
                .onBackpressureDrop()
                .concatMap(t -> refreshNow().onErrorResume(e -> {
                    log.warn("last success metric not refreshed: {}", e.toString());
                    return Mono.empty();
                }), 1)
                .subscribe();
    }

    @Override
    public void stop() {
        Disposable current = this.loop;
        if (current != null) {
            current.dispose();
            this.loop = null;
        }
    }

    @Override
    public boolean isRunning() {
        return this.loop != null && !this.loop.isDisposed();
    }
}
