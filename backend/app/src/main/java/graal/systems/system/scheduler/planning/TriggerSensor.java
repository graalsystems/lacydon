// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.scheduler.planning;

import graal.systems.core.date.InstantFactory;
import graal.systems.jdbc.cluster.LeaderElection;
import graal.systems.system.port.TriggerManagerInputPort;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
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

/**
 * Le capteur des déclencheurs sur arrivée de fichier (2026-10-10, F3.11, ADR 0046) : toutes les
 * {@code graal.system.triggers.poll} (30 s), sur la réplique LEADER seulement (même élection que le
 * suivi des runs), il liste le préfixe de chaque déclencheur {@code object_created} actif et lance la
 * cible pour chaque objet NOUVEAU ({@code TriggerManager#scanObjects}). Pas de notification du RGW :
 * l'interrogation ne demande rien à la plateforme, et la mémoire des événements dédoublonne.
 */
@Slf4j
@Service
public class TriggerSensor implements SmartLifecycle {

    private final TriggerManagerInputPort triggers;
    private final LeaderElection leadership;
    private final InstantFactory instantFactory;
    private final boolean enabled;
    private final Duration poll;
    private volatile Disposable loop;

    @Autowired
    public TriggerSensor(@Lazy TriggerManagerInputPort triggers, ObjectProvider<LeaderElection> leadership,
                         InstantFactory instantFactory,
                         @Value("${graal.system.triggers.enabled:true}") boolean enabled,
                         @Value("${graal.system.triggers.poll:PT30S}") Duration poll) {
        this(triggers, leadership.getIfAvailable(() -> LeaderElection.ALWAYS), instantFactory, enabled, poll);
    }

    public TriggerSensor(TriggerManagerInputPort triggers, LeaderElection leadership, InstantFactory instantFactory,
                         boolean enabled, Duration poll) {
        this.triggers = triggers;
        this.leadership = leadership;
        this.instantFactory = instantFactory;
        this.enabled = enabled;
        this.poll = poll;
    }

    /** Un tour : les événements lancés. Rien si la réplique n'est pas leader. */
    public Mono<Long> tick(Instant now) {
        if (!this.leadership.isLeader()) {
            return Mono.just(0L);
        }
        return this.triggers.scanObjects(now).count();
    }

    @Override
    public void start() {
        if (!this.enabled) {
            log.info("capteur des déclencheurs : coupé (graal.system.triggers.enabled=false)");
            return;
        }
        this.loop = Flux.interval(this.poll, this.poll, Schedulers.boundedElastic())
                .onBackpressureDrop()
                .concatMap(t -> tick(this.instantFactory.now())
                        .onErrorResume(e -> {
                            log.error("capteur des déclencheurs : tour en échec", e);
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
