package graal.systems.system.scheduler.planning;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.jdbc.cluster.LeaderElection;
import graal.systems.system.port.RunRetentionManagerInputPort;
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

/**
 * The purge of what survives a run's pod (lots L3 and L4, ADR 0083 §4): log tail and execution report
 * older than {@code graal.system.run-retention.days} days (30 by default, {@code 0} turns the purge off).
 *
 * <p>Same mechanism as {@link WorkspaceIdleSweeper} (backend scheduled task): a {@code SmartLifecycle}
 * that runs every {@code graal.system.run-retention.purge-interval} (1 h) on the LEADER replica
 * only (PostgreSQL advisory lock), all tenants together. A failure is logged and the
 * next sweep resumes.</p>
 */
@Slf4j
@Service
public class RunRetentionSweeper implements SmartLifecycle {

    private final RunRetentionManagerInputPort retention;
    private final LeaderElection leadership;
    private final Duration interval;
    private volatile Disposable loop;

    @Autowired
    public RunRetentionSweeper(RunRetentionManagerInputPort retention, ObjectProvider<LeaderElection> leadership,
                               @Value("${graal.system.run-retention.purge-interval:PT1H}") Duration interval) {
        this(retention, leadership.getIfAvailable(() -> LeaderElection.ALWAYS), interval);
    }

    RunRetentionSweeper(RunRetentionManagerInputPort retention, LeaderElection leadership, Duration interval) {
        this.retention = retention;
        this.leadership = leadership;
        this.interval = interval;
    }

    /** One sweep: the number of rows deleted. Nothing outside the leader. */
    Mono<Long> sweep() {
        if (!this.leadership.isLeader()) {
            return Mono.just(0L);
        }
        return this.retention.purgeExpired()
                .doOnNext(removed -> {
                    if (removed > 0) {
                        log.info("run logs and reports purged: {} row(s) past the retention period", removed);
                    }
                });
    }

    @Override
    public void start() {
        this.loop = Flux.interval(this.interval, this.interval, Schedulers.boundedElastic())
                .onBackpressureDrop()
                .concatMap(t -> sweep().onErrorResume(e -> {
                    log.error("purge of run logs failed", e);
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
