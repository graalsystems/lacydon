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
 * The stopping of idle workspaces (debt 58, 2026-10-06).
 *
 * <p>Every {@code interval}, the LEADER replica — the same election as run watching
 * ({@code RunEventWatcher}, PostgreSQL advisory lock) — re-reads the workspaces of all tenants
 * with no activity for {@code after} (last relayed request recorded by {@code WorkspaceActivityManager},
 * failing that the creation), asks the orchestrator for the state of each one and stops those that are running,
 * through the SAME path as {@code POST /workspaces/{id}/stop} ({@code WorkspaceManager.stopWorkspace}), under
 * the tenant's system identity. An already stopped workspace is not touched; a failure on one workspace
 * does not stop the sweep.</p>
 *
 * <p>{@code graal.system.workspace.idle-stop.after}: 2 h by default, {@code 0} turns the sweep off.</p>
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
     * One sweep: the number of workspaces stopped. Nothing outside the leader, nothing when turned off.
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
                                                .doOnNext(w -> log.info("workspace {} ({}) stopped: idle for more than {}", w.getId(), idle.tenantId(), this.after))),
                                idle.tenantId(), this.issuers)
                        .onErrorResume(e -> {
                            log.warn("workspace {} ({}): unable to stop for inactivity: {}", idle.workspace().getId(), idle.tenantId(), e.toString());
                            return Mono.empty();
                        }))
                .count();
    }

    @Override
    public void start() {
        if (!enabled()) {
            log.info("stopping of idle workspaces: disabled (graal.system.workspace.idle-stop.after=0)");
            return;
        }
        log.info("stopping of idle workspaces: beyond {}, sweep every {} (leader only)", this.after, this.interval);
        this.loop = Flux.interval(this.interval, this.interval, Schedulers.boundedElastic())
                .onBackpressureDrop()
                .concatMap(t -> sweep(this.instantFactory.now())
                        .onErrorResume(e -> {
                            log.error("stopping of idle workspaces: sweep failed", e);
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
