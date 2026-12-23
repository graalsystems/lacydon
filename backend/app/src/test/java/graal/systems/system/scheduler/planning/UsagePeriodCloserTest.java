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
 * The monthly closing of usage periods ({@link UsagePeriodCloser}, 2026-10-26), in CONTROLLED TIME
 * (injected clock). The periods repository is an in-memory double that follows the same rule as the UPSERT
 * of {@code R2dbcUsagePeriodRepositoryAdapterImpl} (tested on PostgreSQL by {@code UsagePeriodsOnPostgresTest}).
 */
class UsagePeriodCloserTest {

    static final Instant OCT_10 = Instant.parse("2026-10-10T00:00:00Z");
    static final Instant NOV_1 = Instant.parse("2026-11-01T00:00:00Z");
    static final Instant LAST_INSTANT_OF_OCTOBER = Instant.parse("2026-10-31T23:59:59.999Z");

    /** The periods repository, in memory: same rule as the conditional UPSERT. */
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
        this.periods.resources.add(new UsagePeriodRepositoryAdapter.OpenResource(UsagePeriods.ENDPOINT, "t1", id, "project-1"));
        this.periods.since.put(id, created);
        Mockito.when(this.endpoints.findEndpointById(this.tenant, id)).thenReturn(Mono.just(endpoint));
        return endpoint;
    }

    private long close() {
        return this.closer.close(this.clock.get()).block();
    }

    @Test
    @DisplayName("an endpoint created on October 10 and never deleted: October is billed on November 1, dated the last instant of October")
    void aLongRunningEndpointIsBilledEveryMonth() {
        endpoint("ep-1", OCT_10);

        assertThat(close()).isEqualTo(1);

        assertThat(this.written).hasSize(1);
        Usage october = this.written.get(0);
        assertThat(october.getQuantity()).as("22 days").isEqualTo(22L * 24 * 60);
        assertThat(october.getCreated()).as("in the October invoice (upper bound: November 1 − 1 ms)").isEqualTo(LAST_INSTANT_OF_OCTOBER);
        assertThat(october.getProductReference()).isEqualTo("gpu-small");
        assertThat(october.getDimensions()).containsEntry("endpoint_id", "ep-1").containsEntry("project_id", "project-1");

        assertThat(close()).as("replayed (another tick, restart): nothing more").isZero();
        assertThat(this.written).hasSize(1);

        // November: deleted on the 15th, deletion only bills from the 1st to the 15th (EndpointManager → UsagePeriods.close).
        Instant nov15 = Instant.parse("2026-11-15T00:00:00Z");
        Endpoint endpoint = this.endpoints.findEndpointById(this.tenant, "ep-1").block();
        UsagePeriods.close(this.periods, this.usages, this.tenant, UsagePeriods.endpoint(endpoint, "project-1"), nov15).block();
        assertThat(this.written).hasSize(2);
        assertThat(this.written.get(1).getQuantity()).as("14 days, not 36").isEqualTo(14L * 24 * 60);
        assertThat(this.written.get(1).getCreated()).isEqualTo(nov15.minusMillis(1));
        assertThat(this.written.stream().mapToLong(Usage::getQuantity).sum()).as("from October 10 to November 15, no more and no less")
                .isEqualTo(Duration.between(OCT_10, nov15).toMinutes());
    }

    @Test
    @DisplayName("an endpoint created this month is not closed; not the leader, nothing")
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
    @DisplayName("workspace running since October 20, managed stream, Trino warehouse (without dedicated instance): each by its own rule")
    void workspacesStreamsAndWarehouses() {
        Workspace workspace = new Workspace();
        workspace.setId("ws-1");
        workspace.setInstanceType("cpu-2");
        workspace.setProjectId("project-2");
        Instant oct20 = Instant.parse("2026-10-20T12:00:00Z");
        this.periods.resources.add(new UsagePeriodRepositoryAdapter.OpenResource(UsagePeriods.WORKSPACE, "t1", "ws-1", "project-2"));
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

        assertThat(close()).as("the workspace and the warehouse (reserved period, nothing to bill); the stream deleted in the meantime: no").isEqualTo(2);

        assertThat(this.written).hasSize(1);
        assertThat(this.written.get(0).getQuantity()).as("11 and a half days").isEqualTo((11L * 24 + 12) * 60);
        assertThat(this.written.get(0).getDimensions()).containsEntry("workspace_id", "ws-1").containsEntry("project_id", "project-2");
        assertThat(close()).as("the Trino warehouse is marked closed: it does not come back on every tick").isZero();
    }

    @Test
    @DisplayName("boundary: the 1st of the month at 00:00 UTC")
    void monthStart() {
        assertThat(UsagePeriodCloser.monthStart(Instant.parse("2026-11-01T00:00:00Z"))).isEqualTo(NOV_1);
        assertThat(UsagePeriodCloser.monthStart(Instant.parse("2026-10-31T23:59:59Z"))).isEqualTo(Instant.parse("2026-10-01T00:00:00Z"));
        assertThat(UsagePeriodCloser.monthStart(Instant.parse("2026-12-17T08:00:00Z"))).isEqualTo(Instant.parse("2026-12-01T00:00:00Z"));
    }

    @Test
    @DisplayName("disabled by graal.system.usage-periods.interval=0")
    void disabled() {
        UsagePeriodCloser off = new UsagePeriodCloser(this.periods, this.usages, null, null, null, null, null,
                LeaderElection.ALWAYS, this.clock::get, Duration.ZERO, null);
        endpoint("ep-1", OCT_10);
        assertThat(off.close(this.clock.get()).block()).isZero();
        Mockito.verify(this.usages, Mockito.never()).createUsage(eq(this.tenant), any());
    }
}
