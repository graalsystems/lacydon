package graal.systems.system.scheduler.planning;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.core.Usage;
import graal.systems.jdbc.cluster.LeaderElection;
import graal.systems.system.DataWarehouse;
import graal.systems.system.Endpoint;
import graal.systems.system.Workspace;
import graal.systems.system.adapter.DataWarehouseRepositoryAdapter;
import graal.systems.system.adapter.EndpointRepositoryAdapter;
import graal.systems.system.adapter.StreamRepositoryAdapter;
import graal.systems.system.adapter.TenantRegistryAdapter;
import graal.systems.system.adapter.UsagePeriodRepositoryAdapter;
import graal.systems.system.adapter.UsageRepositoryAdapter;
import graal.systems.system.adapter.WorkspaceRepositoryAdapter;
import graal.systems.system.domain.UsagePeriods;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;

/**
 * La clôture mensuelle des périodes d'usage ({@link UsagePeriodCloser}, 2026-10-26), en TEMPS CONTRÔLÉ
 * (horloge injectée). Le dépôt des périodes est un double en mémoire qui suit la même règle que l'UPSERT
 * de {@code R2dbcUsagePeriodRepositoryAdapterImpl} (éprouvé sur PostgreSQL par {@code UsagePeriodsOnPostgresTest}).
 */
class UsagePeriodCloserTest {

    static final Instant OCT_10 = Instant.parse("2026-10-10T00:00:00Z");
    static final Instant NOV_1 = Instant.parse("2026-11-01T00:00:00Z");
    static final Instant LAST_INSTANT_OF_OCTOBER = Instant.parse("2026-10-31T23:59:59.999Z");

    /** Le dépôt des périodes, en mémoire : même règle que l'UPSERT conditionnel. */
    static final class Periods implements UsagePeriodRepositoryAdapter {
        final Map<String, Instant> billedUntil = new HashMap<>();
        final List<OpenResource> resources = new ArrayList<>();
        final Map<String, Instant> since = new HashMap<>();

        @Override
        public synchronized Mono<Optional<Instant>> claim(String tenantId, String kind, String resourceId, Instant until) {
            String key = kind + "/" + resourceId;
            Instant previous = this.billedUntil.get(key);
            if (previous != null && !previous.isBefore(until)) {
                return Mono.empty();
            }
            this.billedUntil.put(key, until);
            return Mono.just(Optional.ofNullable(previous));
        }

        @Override
        public Flux<OpenResource> findOpenResources(Instant boundary) {
            return Flux.fromIterable(this.resources)
                    .filter(r -> this.since.get(r.resourceId()).isBefore(boundary))
                    .filter(r -> {
                        Instant until = this.billedUntil.get(r.kind() + "/" + r.resourceId());
                        return until == null || until.isBefore(boundary);
                    });
        }
    }

    Periods periods;
    UsageRepositoryAdapter usages;
    EndpointRepositoryAdapter endpoints;
    WorkspaceRepositoryAdapter workspaces;
    StreamRepositoryAdapter streams;
    DataWarehouseRepositoryAdapter dataWarehouses;
    final AtomicReference<Instant> clock = new AtomicReference<>(NOV_1.plusSeconds(300));
    final AtomicBoolean leader = new AtomicBoolean(true);
    final List<Usage> written = new ArrayList<>();
    Tenant tenant;
    UsagePeriodCloser closer;

    @BeforeEach
    void setUp() {
        this.periods = new Periods();
        this.usages = Mockito.mock(UsageRepositoryAdapter.class);
        Mockito.when(this.usages.createUsage(any(), any())).thenAnswer(call -> {
            Usage line = call.getArgument(1);
            this.written.add(line);
            return Mono.just(line);
        });
        TenantRegistryAdapter tenants = Mockito.mock(TenantRegistryAdapter.class);
        this.tenant = new Tenant();
        this.tenant.setId("t1");
        Mockito.when(tenants.findTenantById("t1")).thenReturn(Mono.just(this.tenant));
        this.endpoints = Mockito.mock(EndpointRepositoryAdapter.class);
        this.workspaces = Mockito.mock(WorkspaceRepositoryAdapter.class);
        this.streams = Mockito.mock(StreamRepositoryAdapter.class);
        this.dataWarehouses = Mockito.mock(DataWarehouseRepositoryAdapter.class);
        LeaderElection election = new LeaderElection() {
            @Override
            public boolean isLeader() {
                return UsagePeriodCloserTest.this.leader.get();
            }

            @Override
            public Flux<Boolean> leadership() {
                return Flux.never();
            }
        };
        this.closer = new UsagePeriodCloser(this.periods, this.usages, tenants, this.endpoints, this.workspaces, this.streams,
                this.dataWarehouses, election, this.clock::get, Duration.ofMinutes(15), null);
    }

    private Endpoint endpoint(String id, Instant created) {
        Endpoint endpoint = new Endpoint();
        endpoint.setId(id);
        endpoint.setInstanceType("gpu-small");
        endpoint.setCreated(created);
        this.periods.resources.add(new UsagePeriodRepositoryAdapter.OpenResource(UsagePeriods.ENDPOINT, "t1", id, "projet-1"));
        this.periods.since.put(id, created);
        Mockito.when(this.endpoints.findEndpointById(this.tenant, id)).thenReturn(Mono.just(endpoint));
        return endpoint;
    }

    private long close() {
        return this.closer.close(this.clock.get()).block();
    }

    @Test
    @DisplayName("un endpoint créé le 10 octobre et jamais supprimé : octobre est facturé au 1er novembre, daté du dernier instant d'octobre")
    void aLongRunningEndpointIsBilledEveryMonth() {
        endpoint("ep-1", OCT_10);

        assertThat(close()).isEqualTo(1);

        assertThat(this.written).hasSize(1);
        Usage october = this.written.get(0);
        assertThat(october.getQuantity()).as("22 jours").isEqualTo(22L * 24 * 60);
        assertThat(october.getCreated()).as("dans la facture d'octobre (borne haute : 1er novembre − 1 ms)").isEqualTo(LAST_INSTANT_OF_OCTOBER);
        assertThat(october.getProductReference()).isEqualTo("gpu-small");
        assertThat(october.getDimensions()).containsEntry("endpoint_id", "ep-1").containsEntry("project_id", "projet-1");

        assertThat(close()).as("rejoué (autre tic, redémarrage) : rien de plus").isZero();
        assertThat(this.written).hasSize(1);

        // Novembre : supprimé le 15, la suppression ne facture que du 1er au 15 (EndpointManager → UsagePeriods.close).
        Instant nov15 = Instant.parse("2026-11-15T00:00:00Z");
        Endpoint endpoint = this.endpoints.findEndpointById(this.tenant, "ep-1").block();
        UsagePeriods.close(this.periods, this.usages, this.tenant, UsagePeriods.endpoint(endpoint, "projet-1"), nov15).block();
        assertThat(this.written).hasSize(2);
        assertThat(this.written.get(1).getQuantity()).as("14 jours, pas 36").isEqualTo(14L * 24 * 60);
        assertThat(this.written.get(1).getCreated()).isEqualTo(nov15.minusMillis(1));
        assertThat(this.written.stream().mapToLong(Usage::getQuantity).sum()).as("du 10 octobre au 15 novembre, ni plus ni moins")
                .isEqualTo(Duration.between(OCT_10, nov15).toMinutes());
    }

    @Test
    @DisplayName("un endpoint créé ce mois-ci n'est pas clos ; hors du leader, rien")
    void onlyTheLeaderClosesOnlyWhatRanLastMonth() {
        endpoint("ep-new", NOV_1.plusSeconds(60));
        endpoint("ep-old", OCT_10);
        this.leader.set(false);
        assertThat(close()).isZero();
        assertThat(this.written).isEmpty();

        this.leader.set(true);
        assertThat(close()).isEqualTo(1);
        assertThat(this.written).extracting(u -> u.getDimensions().get("endpoint_id")).containsExactly("ep-old");
    }

    @Test
    @DisplayName("espace en marche depuis le 20 octobre, flux géré, entrepôt Trino (sans instance dédiée) : chacun selon sa règle")
    void workspacesStreamsAndWarehouses() {
        Workspace workspace = new Workspace();
        workspace.setId("ws-1");
        workspace.setInstanceType("cpu-2");
        workspace.setProjectId("projet-2");
        Instant oct20 = Instant.parse("2026-10-20T12:00:00Z");
        this.periods.resources.add(new UsagePeriodRepositoryAdapter.OpenResource(UsagePeriods.WORKSPACE, "t1", "ws-1", "projet-2"));
        this.periods.since.put("ws-1", oct20);
        Mockito.when(this.workspaces.findWorkspaceById(this.tenant, "ws-1")).thenReturn(Mono.just(workspace));
        Mockito.when(this.workspaces.findRunningSince(this.tenant, "ws-1")).thenReturn(Mono.just(oct20));

        DataWarehouse trino = new DataWarehouse();
        trino.setId("dw-1");
        trino.setType("managed");
        trino.setCreated(OCT_10);
        trino.setOptions(new graal.systems.system.TrinoOptions());
        this.periods.resources.add(new UsagePeriodRepositoryAdapter.OpenResource(UsagePeriods.DATAWAREHOUSE, "t1", "dw-1", null));
        this.periods.since.put("dw-1", OCT_10);
        Mockito.when(this.dataWarehouses.findDataWarehouseById(this.tenant, "dw-1")).thenReturn(Mono.just(trino));

        this.periods.resources.add(new UsagePeriodRepositoryAdapter.OpenResource(UsagePeriods.STREAM, "t1", "st-gone", null));
        this.periods.since.put("st-gone", OCT_10);
        Mockito.when(this.streams.findStreamById(this.tenant, "st-gone")).thenReturn(Mono.empty());

        assertThat(close()).as("l'espace et l'entrepôt (période réservée, rien à facturer) ; le flux supprimé entre-temps : non").isEqualTo(2);

        assertThat(this.written).hasSize(1);
        assertThat(this.written.get(0).getQuantity()).as("11 jours et demi").isEqualTo((11L * 24 + 12) * 60);
        assertThat(this.written.get(0).getDimensions()).containsEntry("workspace_id", "ws-1").containsEntry("project_id", "projet-2");
        assertThat(close()).as("l'entrepôt Trino est noté clos : il ne revient pas à chaque tic").isZero();
    }

    @Test
    @DisplayName("borne : le 1er du mois à 0 h UTC")
    void monthStart() {
        assertThat(UsagePeriodCloser.monthStart(Instant.parse("2026-11-01T00:00:00Z"))).isEqualTo(NOV_1);
        assertThat(UsagePeriodCloser.monthStart(Instant.parse("2026-10-31T23:59:59Z"))).isEqualTo(Instant.parse("2026-10-01T00:00:00Z"));
        assertThat(UsagePeriodCloser.monthStart(Instant.parse("2026-12-17T08:00:00Z"))).isEqualTo(Instant.parse("2026-12-01T00:00:00Z"));
    }

    @Test
    @DisplayName("coupée par graal.system.usage-periods.interval=0")
    void disabled() {
        UsagePeriodCloser off = new UsagePeriodCloser(this.periods, this.usages, null, null, null, null, null,
                LeaderElection.ALWAYS, this.clock::get, Duration.ZERO, null);
        endpoint("ep-1", OCT_10);
        assertThat(off.close(this.clock.get()).block()).isZero();
        Mockito.verify(this.usages, Mockito.never()).createUsage(eq(this.tenant), any());
    }
}
