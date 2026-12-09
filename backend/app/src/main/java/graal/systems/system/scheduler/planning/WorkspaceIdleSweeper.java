package graal.systems.system.scheduler.planning;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.SystemAuthentications;
import graal.systems.core.date.InstantFactory;
import graal.systems.jdbc.cluster.LeaderElection;
import graal.systems.system.adapter.TenantRegistryAdapter;
import graal.systems.system.adapter.WorkspaceRepositoryAdapter;
import graal.systems.system.port.WorkspaceManagerInputPort;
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

/**
 * L'arrêt des espaces de travail inactifs (dette 58, 2026-10-06).
 *
 * <p>Toutes les {@code interval}, la réplique LEADER — la même élection que le suivi des runs
 * ({@code RunEventWatcher}, verrou consultatif PostgreSQL) — relit les espaces de tous les locataires
 * sans activité depuis {@code after} (dernière requête relayée notée par {@code WorkspaceActivityManager},
 * à défaut la création), demande l'état de chacun à l'ordonnanceur et arrête ceux qui tournent, par le
 * MÊME chemin que {@code POST /workspaces/{id}/stop} ({@code WorkspaceManager.stopWorkspace}), sous
 * l'identité système du locataire. Un espace déjà arrêté n'est pas touché ; un échec sur un espace
 * n'arrête pas le balayage.</p>
 *
 * <p>{@code graal.system.workspace.idle-stop.after} : 2 h par défaut, {@code 0} coupe le balayage.</p>
 */
@Slf4j
@Service
public class WorkspaceIdleSweeper implements SmartLifecycle {

    static final String RUNNING = "running";

    private final WorkspaceRepositoryAdapter workspaceRepositoryAdapter;
    private final TenantRegistryAdapter tenantRegistryAdapter;
    private final WorkspaceManagerInputPort workspaceManagerInputPort;
    private final LeaderElection leadership;
    private final InstantFactory instantFactory;
    private final Duration after;
    private final Duration interval;
    private final String issuers;
    private volatile Disposable loop;

    @Autowired
    public WorkspaceIdleSweeper(WorkspaceRepositoryAdapter workspaceRepositoryAdapter, TenantRegistryAdapter tenantRegistryAdapter,
                                WorkspaceManagerInputPort workspaceManagerInputPort, ObjectProvider<LeaderElection> leadership,
                                InstantFactory instantFactory,
                                @Value("${graal.system.workspace.idle-stop.after:PT2H}") Duration after,
                                @Value("${graal.system.workspace.idle-stop.interval:PT5M}") Duration interval,
                                @Value("${keycloak.issuers:}") String issuers) {
        this(workspaceRepositoryAdapter, tenantRegistryAdapter, workspaceManagerInputPort,
                leadership.getIfAvailable(() -> LeaderElection.ALWAYS), instantFactory, after, interval, issuers);
    }

    WorkspaceIdleSweeper(WorkspaceRepositoryAdapter workspaceRepositoryAdapter, TenantRegistryAdapter tenantRegistryAdapter,
                         WorkspaceManagerInputPort workspaceManagerInputPort, LeaderElection leadership, InstantFactory instantFactory,
                         Duration after, Duration interval, String issuers) {
        this.workspaceRepositoryAdapter = workspaceRepositoryAdapter;
        this.tenantRegistryAdapter = tenantRegistryAdapter;
        this.workspaceManagerInputPort = workspaceManagerInputPort;
        this.leadership = leadership;
        this.instantFactory = instantFactory;
        this.after = after;
        this.interval = interval;
        this.issuers = issuers;
    }

    boolean enabled() {
        return this.after != null && !this.after.isZero() && !this.after.isNegative();
    }

    /**
     * Un balayage : le nombre d'espaces arrêtés. Rien hors du leader, rien quand coupé.
     */
    Mono<Long> sweep(Instant now) {
        if (!enabled() || !this.leadership.isLeader()) {
            return Mono.just(0L);
        }
        return this.workspaceRepositoryAdapter.findIdleWorkspaces(now.minus(this.after))
                .concatMap(idle -> SystemAuthentications.runAsSystem(
                                this.tenantRegistryAdapter.findTenantById(idle.tenantId())
                                        .flatMap(tenant -> this.workspaceManagerInputPort.findWorkspaceById(tenant, idle.workspace().getId())
                                                .filter(w -> RUNNING.equals(w.getStatus()))
                                                .flatMap(w -> this.workspaceManagerInputPort.stopWorkspace(tenant, w.getId()))
                                                .doOnNext(w -> log.info("espace {} ({}) arrêté : inactif depuis plus de {}", w.getId(), idle.tenantId(), this.after))),
                                idle.tenantId(), this.issuers)
                        .onErrorResume(e -> {
                            log.warn("espace {} ({}) : arrêt sur inactivité impossible : {}", idle.workspace().getId(), idle.tenantId(), e.toString());
                            return Mono.empty();
                        }))
                .count();
    }

    @Override
    public void start() {
        if (!enabled()) {
            log.info("arrêt des espaces inactifs : coupé (graal.system.workspace.idle-stop.after=0)");
            return;
        }
        log.info("arrêt des espaces inactifs : au-delà de {}, balayage toutes les {} (leader seulement)", this.after, this.interval);
        this.loop = Flux.interval(this.interval, this.interval, Schedulers.boundedElastic())
                .onBackpressureDrop()
                .concatMap(t -> sweep(this.instantFactory.now())
                        .onErrorResume(e -> {
                            log.error("arrêt des espaces inactifs : balayage en échec", e);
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
