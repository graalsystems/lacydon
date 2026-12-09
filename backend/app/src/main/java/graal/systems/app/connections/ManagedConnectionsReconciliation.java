package graal.systems.app.connections;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.jdbc.cluster.LeaderElection;
import graal.systems.system.port.ManagedConnectionsInputPort;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;

import java.time.Duration;

/**
 * Le RATTRAPAGE des connexions des ressources gérées (ADR 0108) : les entrepôts, flux et buckets gérés créés AVANT
 * l'ADR reçoivent leur connexion de la plateforme. Une fois par
 * processus, sur la réplique LEADER (dès qu'elle le devient : l'élection n'est pas forcément faite à
 * {@code ApplicationReadyEvent}), borné par {@code graal.connections.managed.reconcile-timeout}. Idempotent : une
 * ressource qui a déjà sa connexion n'est pas touchée ; deux leaders pendant la fenêtre de bascule ne posent pas deux
 * lignes (index uniques). Le journal ne porte que des COMPTES. {@code graal.connections.managed.reconcile-on-startup=false}
 * le coupe.
 */
@Slf4j
@Component
public class ManagedConnectionsReconciliation {

    private final ObjectProvider<ManagedConnectionsInputPort> port;
    private final ObjectProvider<LeaderElection> leaderElection;
    private final boolean onStartup;
    private final Duration timeout;
    private volatile Disposable running;

    public ManagedConnectionsReconciliation(ObjectProvider<ManagedConnectionsInputPort> port, ObjectProvider<LeaderElection> leaderElection,
                                            @Value("${graal.connections.managed.reconcile-on-startup:true}") boolean onStartup,
                                            @Value("${graal.connections.managed.reconcile-timeout:PT10M}") Duration timeout) {
        this.port = port;
        this.leaderElection = leaderElection;
        this.onStartup = onStartup;
        this.timeout = timeout;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void reconcileOnStartup() {
        ManagedConnectionsInputPort managed = this.port.getIfAvailable();
        if (!this.onStartup || managed == null) {
            return;
        }
        LeaderElection election = this.leaderElection.getIfAvailable(() -> LeaderElection.ALWAYS);
        this.running = election.leadership()
                .filter(Boolean::booleanValue)
                .next()
                .flatMap(leader -> run(managed))
                .subscribe(
                        report -> {
                            if (report.created() + report.removed() + report.failed() > 0) {
                                log.info("Connexions des ressources gérées : {} créée(s), {} déjà là, {} ressource(s) sans projet, {} retirée(s), {} en échec",
                                        report.created(), report.present(), report.unattached(), report.removed(), report.failed());
                            }
                        },
                        error -> log.error("Rattrapage des connexions des ressources gérées interrompu ({})", error.getClass().getSimpleName()));
    }

    Mono<ManagedConnectionsInputPort.Report> run(ManagedConnectionsInputPort managed) {
        return managed.reconcile().timeout(this.timeout);
    }

    @jakarta.annotation.PreDestroy
    void stop() {
        Disposable current = this.running;
        if (current != null) {
            current.dispose();
        }
    }
}
