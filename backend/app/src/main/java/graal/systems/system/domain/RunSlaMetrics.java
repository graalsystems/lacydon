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
 * Les métriques de run exposées sur l'actuator existant ({@code /actuator/prometheus}, lot L5, 2026-10-21) :
 * <ul>
 *   <li>{@code graal_run_duration_seconds} (timer) : durée des runs terminés (création → fin), à chaque
 *   évènement de fin traité par CETTE réplique ;</li>
 *   <li>{@code graal_run_last_success_timestamp_seconds} (jauge) : horodatage Unix du dernier succès de
 *   chaque job, relu en base toutes les {@code refresh} par chaque réplique (une jauge est lue sur la
 *   réplique qui répond au scrape).</li>
 * </ul>
 *
 * <p><b>Cardinalité bornée.</b> Étiquettes {@code tenant}, {@code project}, {@code job} (identifiants,
 * jamais de nom libre) : une série par job. Au plus {@code graal.metrics.runs.max-series} (500 par
 * défaut) séries distinctes sont créées ; au-delà, un job nouveau est cumulé dans l'unique série
 * {@code tenant="_other",project="_other",job="_other"}. Pour la jauge, seuls les {@code max-series}
 * jobs réussis le plus récemment sont exposés. Total : au plus {@code max-series + 1} séries par
 * métrique et par réplique. {@code graal.metrics.runs.enabled=false} supprime tout.</p>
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
                .description("Horodatage Unix du dernier succès du job")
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

    /** À la fin d'un run : la durée entre création et fin. Sans effet pour un statut non terminal. */
    public void recordRun(String tenantId, String projectId, String jobId, String status, Instant created, Instant finished) {
        if (!terminal(status) || created == null || finished == null) {
            return;
        }
        try {
            Duration d = Duration.between(created, finished);
            Timer.builder(DURATION)
                    .description("Durée des runs terminés")
                    .tags(tagsFor(tenantId, projectId, jobId))
                    .register(this.registry)
                    .record(d.isNegative() ? Duration.ZERO : d);
        } catch (RuntimeException e) {
            // Une métrique ne doit jamais faire échouer le traitement d'un évènement de run.
            log.warn("métrique de durée de run non enregistrée : {}", e.toString());
        }
    }

    /** Remplace les séries de la jauge par les derniers succès relus ; les jobs disparus sortent. */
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
                    log.warn("métrique du dernier succès non rafraîchie : {}", e.toString());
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
