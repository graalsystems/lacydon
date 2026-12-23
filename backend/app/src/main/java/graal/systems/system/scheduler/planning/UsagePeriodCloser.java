package graal.systems.system.scheduler.planning;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.SystemAuthentications;
import graal.systems.core.Tenant;
import graal.systems.core.date.InstantFactory;
import graal.systems.jdbc.cluster.LeaderElection;
import graal.systems.system.adapter.DataWarehouseRepositoryAdapter;
import graal.systems.system.adapter.EndpointRepositoryAdapter;
import graal.systems.system.adapter.StreamRepositoryAdapter;
import graal.systems.system.adapter.TenantRegistryAdapter;
import graal.systems.system.adapter.UsagePeriodRepositoryAdapter;
import graal.systems.system.adapter.UsagePeriodRepositoryAdapter.OpenResource;
import graal.systems.system.adapter.UsageRepositoryAdapter;
import graal.systems.system.adapter.WorkspaceRepositoryAdapter;
import graal.systems.system.domain.UsagePeriods;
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
import java.time.YearMonth;
import java.time.ZoneOffset;

/**
 * The MONTHLY closing of usage periods (2026-10-26, usage-based billing).
 *
 * <p>A serving endpoint, a running workspace, a stream or a managed warehouse was only billed
 * when it was stopped or deleted: an endpoint running all month did not appear in the
 * month's invoice. Every {@code interval}, the LEADER replica (same election as
 * {@code WorkspaceIdleSweeper} and run watching) re-reads the resources that were running before the 1st of the
 * current month at 00:00 UTC and whose period is not yet closed at that date
 * ({@link UsagePeriodRepositoryAdapter#findOpenResources}), and closes each at that boundary through
 * {@link UsagePeriods#close}: atomic reservation, then usage dated at the last instant of the elapsed month —
 * the one that the month's invoice includes. Replaying has no effect (a reserved period is not reserved twice);
 * a failure on one resource does not stop the sweep, it comes back at the next tick.</p>
 *
 * <p>{@code graal.system.usage-periods.interval}: 15 min by default, {@code 0} turns the closing off.</p>
 */
@Slf4j
@Service
public class UsagePeriodCloser implements SmartLifecycle {

    private final UsagePeriodRepositoryAdapter periods;
    private final UsageRepositoryAdapter usages;
    private final TenantRegistryAdapter tenants;
    private final EndpointRepositoryAdapter endpoints;
    private final WorkspaceRepositoryAdapter workspaces;
    private final StreamRepositoryAdapter streams;
    private final DataWarehouseRepositoryAdapter dataWarehouses;
    private final LeaderElection leadership;
    private final InstantFactory instantFactory;
    private final Duration interval;
    private final String issuers;
    private volatile Disposable loop;

    @Autowired
    public UsagePeriodCloser(UsagePeriodRepositoryAdapter periods, UsageRepositoryAdapter usages, TenantRegistryAdapter tenants,
                             EndpointRepositoryAdapter endpoints, WorkspaceRepositoryAdapter workspaces, StreamRepositoryAdapter streams,
                             DataWarehouseRepositoryAdapter dataWarehouses, ObjectProvider<LeaderElection> leadership,
                             InstantFactory instantFactory,
                             @Value("${graal.system.usage-periods.interval:PT15M}") Duration interval,
                             @Value("${keycloak.issuers:}") String issuers) {
        this(periods, usages, tenants, endpoints, workspaces, streams, dataWarehouses,
                leadership.getIfAvailable(() -> LeaderElection.ALWAYS), instantFactory, interval, issuers);
    }

    UsagePeriodCloser(UsagePeriodRepositoryAdapter periods, UsageRepositoryAdapter usages, TenantRegistryAdapter tenants,
                      EndpointRepositoryAdapter endpoints, WorkspaceRepositoryAdapter workspaces, StreamRepositoryAdapter streams,
                      DataWarehouseRepositoryAdapter dataWarehouses, LeaderElection leadership, InstantFactory instantFactory,
                      Duration interval, String issuers) {
        this.periods = periods;
        this.usages = usages;
        this.tenants = tenants;
        this.endpoints = endpoints;
        this.workspaces = workspaces;
        this.streams = streams;
        this.dataWarehouses = dataWarehouses;
        this.leadership = leadership;
        this.instantFactory = instantFactory;
        this.interval = interval;
        this.issuers = issuers;
    }

    boolean enabled() {
        return this.interval != null && !this.interval.isZero() && !this.interval.isNegative();
    }

    /** The 1st of the month of {@code now}, at 00:00 UTC: the boundary of monthly invoices. */
    static Instant monthStart(Instant now) {
        return YearMonth.from(now.atOffset(ZoneOffset.UTC)).atDay(1).atStartOfDay().toInstant(ZoneOffset.UTC);
    }

    /** A sweep at {@code now}: the number of resources closed. Nothing outside the leader, nothing when turned off. */
    Mono<Long> close(Instant now) {
        if (!enabled() || !this.leadership.isLeader()) {
            return Mono.just(0L);
        }
        Instant boundary = monthStart(now);
        return this.periods.findOpenResources(boundary)
                .concatMap(open -> SystemAuthentications.runAsSystem(
                                this.tenants.findTenantById(open.tenantId())
                                        .flatMap(tenant -> resource(tenant, open)
                                                .flatMap(resource -> UsagePeriods.close(this.periods, this.usages, tenant, resource, boundary)
                                                        .thenReturn(open))),
                                open.tenantId(), this.issuers)
                        .onErrorResume(e -> {
                            log.warn("period {} {} ({}) not closed as of {}: {}", open.kind(), open.resourceId(), open.tenantId(), boundary, e.toString());
                            return Mono.empty();
                        }))
                .count()
                .doOnNext(n -> {
                    if (n > 0) {
                        log.info("closing of the usage periods as of {}: {} resource(s)", boundary, n);
                    }
                });
    }

    /** The resource as the invoice sees it; empty if it disappeared (or stopped) in the meantime. */
    private Mono<UsagePeriods.Resource> resource(Tenant tenant, OpenResource open) {
        return switch (open.kind()) {
            case UsagePeriods.ENDPOINT -> this.endpoints.findEndpointById(tenant, open.resourceId())
                    .map(endpoint -> UsagePeriods.endpoint(endpoint, open.projectId()));
            case UsagePeriods.WORKSPACE -> this.workspaces.findWorkspaceById(tenant, open.resourceId())
                    .flatMap(workspace -> this.workspaces.findRunningSince(tenant, workspace.getId())
                            .map(since -> UsagePeriods.workspace(workspace, since)));
            case UsagePeriods.STREAM -> this.streams.findStreamById(tenant, open.resourceId()).map(UsagePeriods::stream);
            case UsagePeriods.DATAWAREHOUSE -> this.dataWarehouses.findDataWarehouseById(tenant, open.resourceId()).map(UsagePeriods::dataWarehouse);
            default -> Mono.empty();
        };
    }

    @Override
    public void start() {
        if (!enabled()) {
            log.info("closing of the usage periods: disabled (graal.system.usage-periods.interval=0)");
            return;
        }
        log.info("closing of the usage periods: at the change of month, sweep every {} (leader only)", this.interval);
        this.loop = Flux.interval(this.interval, this.interval, Schedulers.boundedElastic())
                .onBackpressureDrop()
                .concatMap(t -> close(this.instantFactory.now())
                        .onErrorResume(e -> {
                            log.error("closing of the usage periods: sweep failed", e);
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
