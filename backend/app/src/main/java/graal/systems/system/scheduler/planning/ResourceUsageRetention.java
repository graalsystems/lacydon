package graal.systems.system.scheduler.planning;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.date.InstantFactory;
import graal.systems.jdbc.cluster.LeaderElection;
import graal.systems.system.adapter.ResourceUsageRepositoryAdapter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Service;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.function.IntFunction;

/**
 * Retention of the measured usage of the {@code graal-run} pods (ADR 0053, update of 2026-10-19,
 * workstream P2): hourly rollup, then bounded purge of the fine samples and of the rollup.
 *
 * <p>Every {@code graal.usage.retention.interval} (10 min), the LEADER replica — the same election
 * as the sampler ({@code ResourceUsageSampler}) and the stopping of idle workspaces
 * ({@link WorkspaceIdleSweeper}) — makes a pass:</p>
 * <ol>
 *   <li><strong>rollup</strong>: each CLOSED hour (ended for {@link #GRACE}, the time for a late
 *       sample to be written) that follows the last rolled-up hour and carries at least one fine sample, in
 *       order, at most {@link #MAX_HOURS_PER_PASS} per pass. The rollup does not wait for the 7 days:
 *       an hour is rolled up as soon as it is closed, while all its fine samples exist —
 *       that is what makes it exact. The write is an upsert per (tenant, scope, hour):
 *       replaying an hour (crash between two statements, two leaders during a switchover) rewrites
 *       it identically, without double counting;</li>
 *   <li><strong>purge of the fine samples</strong> older than
 *       {@code min(hour(now - fine), end of the last rolled-up hour)}: on an hour boundary (no
 *       half-purged hour), and never an hour that the rollup has not read — a broken rollup
 *       stops the purge instead of losing usage;</li>
 *   <li><strong>purge of the rollup</strong> beyond {@code graal.usage.retention.hourly} (90 days).</li>
 * </ol>
 *
 * <p>Each purge proceeds by statements of at most {@code graal.usage.retention.batch-size} rows,
 * at most {@link #MAX_BATCHES_PER_PASS} per table and per pass: a backfill (first deployment,
 * leader long absent) spreads over several passes instead of holding a long lock. Everything goes
 * through R2DBC, on {@code boundedElastic}: nothing blocks an event loop.</p>
 *
 * <p>Out of scope: {@code s_billing.usage} (the billable usage that {@code EventManager} produces at
 * the end of a run) is neither read nor touched here; invoices do not depend on it.</p>
 */
@Slf4j
@Service
public class ResourceUsageRetention implements SmartLifecycle {

    static final Duration HOUR = Duration.ofHours(1);
    /** The delay after the end of an hour before rolling it up: a sample is written in less than 90 s. */
    static final Duration GRACE = Duration.ofMinutes(5);
    /** Hours rolled up at most per pass: a 7-day backfill takes 7 passes. */
    static final int MAX_HOURS_PER_PASS = 24;
    /** Purge statements at most, per table and per pass. */
    static final int MAX_BATCHES_PER_PASS = 20;

    /** What a pass did. */
    record Pass(int hoursRolledUp, long samplesPurged, long hourlyPurged) {
        static final Pass IDLE = new Pass(0, 0, 0);

        boolean idle() {
            return this.hoursRolledUp == 0 && this.samplesPurged == 0 && this.hourlyPurged == 0;
        }
    }

    private final ResourceUsageRepositoryAdapter repository;
    private final LeaderElection leadership;
    private final InstantFactory instantFactory;
    private final Duration fine;
    private final Duration hourly;
    private final Duration interval;
    private final int batchSize;
    private volatile Disposable loop;

    @Autowired
    public ResourceUsageRetention(ResourceUsageRepositoryAdapter repository, ObjectProvider<LeaderElection> leadership,
                                  InstantFactory instantFactory,
                                  @Value("${graal.usage.retention.fine:P7D}") Duration fine,
                                  @Value("${graal.usage.retention.hourly:P90D}") Duration hourly,
                                  @Value("${graal.usage.retention.interval:PT10M}") Duration interval,
                                  @Value("${graal.usage.retention.batch-size:10000}") int batchSize) {
        this(repository, leadership.getIfAvailable(() -> LeaderElection.ALWAYS), instantFactory, fine, hourly, interval, batchSize);
    }

    ResourceUsageRetention(ResourceUsageRepositoryAdapter repository, LeaderElection leadership, InstantFactory instantFactory,
                           Duration fine, Duration hourly, Duration interval, int batchSize) {
        this.repository = repository;
        this.leadership = leadership;
        this.instantFactory = instantFactory;
        this.fine = fine;
        this.hourly = hourly;
        this.interval = interval;
        this.batchSize = Math.max(1, batchSize);
    }

    static Instant floorHour(Instant instant) {
        return instant.truncatedTo(ChronoUnit.HOURS);
    }

    boolean enabled() {
        return this.interval != null && !this.interval.isZero() && !this.interval.isNegative();
    }

    /** A full pass: nothing outside the leader, nothing when turned off. */
    Mono<Pass> pass(Instant now) {
        if (!enabled() || !this.leadership.isLeader()) {
            return Mono.just(Pass.IDLE);
        }
        Instant closed = floorHour(now.minus(GRACE));
        Instant fineCut = floorHour(now.minus(this.fine));
        Instant hourlyCut = floorHour(now.minus(this.hourly));
        return this.repository.rolledUpUntil()
                .defaultIfEmpty(Instant.EPOCH)
                .flatMap(from -> rollUp(from, closed, MAX_HOURS_PER_PASS))
                .flatMap(hours -> this.repository.rolledUpUntil()
                        // Without any rollup, nothing has been read: no fine sample is purged.
                        .flatMap(until -> purge(limit -> this.repository.purgeSamplesBefore(min(fineCut, until), limit), MAX_BATCHES_PER_PASS))
                        .defaultIfEmpty(0L)
                        .flatMap(samples -> purge(limit -> this.repository.purgeHourlyBefore(hourlyCut, limit), MAX_BATCHES_PER_PASS)
                                .map(purged -> new Pass(hours, samples, purged))));
    }

    /**
     * The closed hours from {@code from}, in order, skipping those without a sample: we ask for the
     * next first sample rather than going through empty hours.
     */
    Mono<Integer> rollUp(Instant from, Instant closed, int remaining) {
        if (remaining <= 0) {
            return Mono.just(0);
        }
        return this.repository.firstSampleSince(from)
                .map(ResourceUsageRetention::floorHour)
                .filter(hour -> !hour.plus(HOUR).isAfter(closed))
                .flatMap(hour -> this.repository.rollUpHour(hour)
                        .then(rollUp(hour.plus(HOUR), closed, remaining - 1))
                        .map(n -> n + 1))
                .defaultIfEmpty(0);
    }

    /** Statements of at most {@code batchSize} rows, until an incomplete statement or {@code remaining}. */
    Mono<Long> purge(IntFunction<Mono<Long>> batch, int remaining) {
        if (remaining <= 0) {
            return Mono.just(0L);
        }
        return batch.apply(this.batchSize)
                .defaultIfEmpty(0L)
                .flatMap(removed -> removed >= this.batchSize
                        ? purge(batch, remaining - 1).map(more -> more + removed)
                        : Mono.just(removed));
    }

    private static Instant min(Instant a, Instant b) {
        return a.isBefore(b) ? a : b;
    }

    @Override
    public void start() {
        if (!enabled()) {
            log.info("usage retention: disabled (graal.usage.retention.interval=0) — detailed readings never aggregated or purged");
            return;
        }
        log.info("usage retention: detailed readings {} then hourly aggregate {}, pass every {} (leader only)",
                this.fine, this.hourly, this.interval);
        this.loop = Flux.interval(this.interval, this.interval, Schedulers.boundedElastic())
                .onBackpressureDrop()
                .concatMap(t -> pass(this.instantFactory.now())
                        .doOnNext(p -> {
                            if (!p.idle()) {
                                log.info("usage retention: {} hour(s) aggregated, {} detailed reading(s) and {} aggregate row(s) purged",
                                        p.hoursRolledUp(), p.samplesPurged(), p.hourlyPurged());
                            }
                        })
                        .onErrorResume(e -> {
                            log.error("usage retention: pass failed", e);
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
