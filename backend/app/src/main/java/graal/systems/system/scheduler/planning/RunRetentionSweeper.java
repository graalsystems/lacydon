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
 * La purge de ce qui survit au pod d'un run (lots L3 et L4, ADR 0083 §4) : fin du journal et rapport d'exécution
 * de plus de {@code graal.system.run-retention.days} jours (30 par défaut, {@code 0} coupe la purge).
 *
 * <p>Même mécanisme que {@link WorkspaceIdleSweeper} (tâche planifiée du backend) : un {@code SmartLifecycle}
 * qui tourne toutes les {@code graal.system.run-retention.purge-interval} (1 h) sur la réplique LEADER
 * seulement (verrou consultatif PostgreSQL), tous locataires confondus. Un échec est journalisé et le
 * balayage suivant reprend.</p>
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

    /** Un balayage : le nombre de lignes supprimées. Rien hors du leader. */
    Mono<Long> sweep() {
        if (!this.leadership.isLeader()) {
            return Mono.just(0L);
        }
        return this.retention.purgeExpired()
                .doOnNext(removed -> {
                    if (removed > 0) {
                        log.info("journaux et rapports de run purgés : {} ligne(s) au-delà de la durée de conservation", removed);
                    }
                });
    }

    @Override
    public void start() {
        this.loop = Flux.interval(this.interval, this.interval, Schedulers.boundedElastic())
                .onBackpressureDrop()
                .concatMap(t -> sweep().onErrorResume(e -> {
                    log.error("purge des journaux de run en échec", e);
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
