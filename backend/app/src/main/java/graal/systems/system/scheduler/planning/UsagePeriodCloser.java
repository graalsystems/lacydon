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
 * La clôture MENSUELLE des périodes d'usage (2026-10-26, facturation à l'usage).
 *
 * <p>Un endpoint de serving, un espace de travail en marche, un flux ou un entrepôt géré n'était facturé
 * qu'à son arrêt ou à sa suppression : un endpoint qui tournait tout le mois n'apparaissait pas dans la
 * facture du mois. Toutes les {@code interval}, la réplique LEADER (même élection que
 * {@code WorkspaceIdleSweeper} et le suivi des runs) relit les ressources qui tournaient avant le 1er du
 * mois courant à 0 h UTC et dont la période n'est pas encore close à cette date
 * ({@link UsagePeriodRepositoryAdapter#findOpenResources}), et clôt chacune à cette borne par
 * {@link UsagePeriods#close} : réservation atomique, puis usage daté du dernier instant du mois écoulé —
 * celui que la facture du mois inclut. Rejouer est sans effet (une période réservée ne l'est pas deux fois) ;
 * un échec sur une ressource n'arrête pas le balayage, elle revient au tic suivant.</p>
 *
 * <p>{@code graal.system.usage-periods.interval} : 15 min par défaut, {@code 0} coupe la clôture.</p>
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

    /** Le 1er du mois de {@code now}, à 0 h UTC : la borne des factures mensuelles. */
    static Instant monthStart(Instant now) {
        return YearMonth.from(now.atOffset(ZoneOffset.UTC)).atDay(1).atStartOfDay().toInstant(ZoneOffset.UTC);
    }

    /** Un balayage à {@code now} : le nombre de ressources closes. Rien hors du leader, rien quand coupé. */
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
                            log.warn("période {} {} ({}) non close au {} : {}", open.kind(), open.resourceId(), open.tenantId(), boundary, e.toString());
                            return Mono.empty();
                        }))
                .count()
                .doOnNext(n -> {
                    if (n > 0) {
                        log.info("clôture des périodes d'usage au {} : {} ressource(s)", boundary, n);
                    }
                });
    }

    /** La ressource telle que la facture la voit ; vide si elle a disparu (ou s'est arrêtée) entre-temps. */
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
            log.info("clôture des périodes d'usage : coupée (graal.system.usage-periods.interval=0)");
            return;
        }
        log.info("clôture des périodes d'usage : au changement de mois, balayage toutes les {} (leader seulement)", this.interval);
        this.loop = Flux.interval(this.interval, this.interval, Schedulers.boundedElastic())
                .onBackpressureDrop()
                .concatMap(t -> close(this.instantFactory.now())
                        .onErrorResume(e -> {
                            log.error("clôture des périodes d'usage : balayage en échec", e);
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
