// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.scheduler.planning;

import graal.systems.core.InternalAuthentication;
import graal.systems.core.SystemAuthentications;
import graal.systems.core.Tenant;
import graal.systems.jdbc.cluster.LeaderElection;
import graal.systems.system.Workspace;
import graal.systems.system.adapter.TenantRegistryAdapter;
import graal.systems.system.adapter.WorkspaceRepositoryAdapter;
import graal.systems.system.adapter.WorkspaceRepositoryAdapter.IdleWorkspace;
import graal.systems.system.port.WorkspaceManagerInputPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Debt 58 (2026-10-06): the sweep stops the workspaces that are inactive AND running, of all
 * tenants, through the path of {@code stopWorkspace}, under the system identity; the leader only;
 * nothing when the duration is 0.
 */
class WorkspaceIdleSweeperTest {

    private static final Instant NOW = Instant.parse("2026-10-06T12:00:00Z");
    private static final Duration AFTER = Duration.ofHours(2);

    private WorkspaceRepositoryAdapter repository;
    private TenantRegistryAdapter tenants;
    private WorkspaceManagerInputPort manager;
    private final List<String> stoppedAsSystem = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() {
        this.repository = Mockito.mock(WorkspaceRepositoryAdapter.class);
        this.tenants = Mockito.mock(TenantRegistryAdapter.class);
        this.manager = Mockito.mock(WorkspaceManagerInputPort.class);
        Mockito.when(this.tenants.findTenantById(ArgumentMatchers.anyString())).thenAnswer(inv -> Mono.just(tenant(inv.getArgument(0))));
        Mockito.when(this.repository.findIdleWorkspaces(NOW.minus(AFTER))).thenReturn(Flux.just(
                new IdleWorkspace("t-a", workspace("ws-a-running")),
                new IdleWorkspace("t-b", workspace("ws-b-stopped")),
                new IdleWorkspace("t-b", workspace("ws-b-running")),
                new IdleWorkspace("t-b", workspace("ws-b-outage"))));
        Map<String, String> status = Map.of("ws-a-running", "running", "ws-b-stopped", "stopped", "ws-b-running", "running");
        Mockito.when(this.manager.findWorkspaceById(ArgumentMatchers.any(), ArgumentMatchers.anyString())).thenAnswer(inv -> {
            String id = inv.getArgument(1);
            if ("ws-b-outage".equals(id)) {
                return Mono.error(new IllegalStateException("cluster unreachable"));
            }
            Workspace w = workspace(id);
            w.setStatus(status.get(id));
            return Mono.just(w);
        });
        Mockito.when(this.manager.stopWorkspace(ArgumentMatchers.any(), ArgumentMatchers.anyString())).thenAnswer(inv -> {
            Tenant tenant = inv.getArgument(0);
            String id = inv.getArgument(1);
            return ReactiveSecurityContextHolder.getContext()
                    .map(c -> (InternalAuthentication) c.getAuthentication())
                    // The system identity OF the workspace's tenant (SystemAuthentications.system).
                    .filter(a -> a.isAdmin() && tenant.getId().equals(a.getTenantId()))
                    .doOnNext(a -> this.stoppedAsSystem.add(tenant.getId() + "/" + id))
                    .thenReturn(workspace(id));
        });
    }

    private static Tenant tenant(String id) {
        Tenant tenant = new Tenant();
        tenant.setId(id);
        return tenant;
    }

    private static Workspace workspace(String id) {
        Workspace workspace = new Workspace();
        workspace.setId(id);
        return workspace;
    }

    private WorkspaceIdleSweeper sweeper(LeaderElection leadership, Duration after) {
        return new WorkspaceIdleSweeper(this.repository, this.tenants, this.manager, leadership, () -> NOW, after, Duration.ofMinutes(5), "");
    }

    @Test
    @DisplayName("stops the RUNNING idle workspaces of all tenants, under the system identity; a stopped one is not touched; a failure does not stop the sweep")
    void stopsOnlyIdleRunningWorkspacesOfAnyTenant() {
        assertThat(sweeper(LeaderElection.ALWAYS, AFTER).sweep(NOW).block()).isEqualTo(2L);
        assertThat(this.stoppedAsSystem).containsExactly("t-a/ws-a-running", "t-b/ws-b-running");
        Mockito.verify(this.manager, Mockito.never()).stopWorkspace(ArgumentMatchers.any(), ArgumentMatchers.eq("ws-b-stopped"));
        Mockito.verify(this.manager, Mockito.never()).stopWorkspace(ArgumentMatchers.any(), ArgumentMatchers.eq("ws-b-outage"));
    }

    @Test
    @DisplayName("0 disables the sweep: nothing is read, nothing is stopped")
    void zeroDisables() {
        WorkspaceIdleSweeper disabled = sweeper(LeaderElection.ALWAYS, Duration.ZERO);
        assertThat(disabled.enabled()).isFalse();
        assertThat(disabled.sweep(NOW).block()).isZero();
        disabled.start();
        assertThat(disabled.isRunning()).isFalse();
        Mockito.verifyNoInteractions(this.repository, this.manager);
    }

    @Test
    @DisplayName("not the leader, nothing; once leader, the same replica sweeps")
    void leaderOnly() {
        Sinks.Many<Boolean> changes = Sinks.many().replay().latest();
        boolean[] leader = {false};
        LeaderElection election = new LeaderElection() {
            @Override
            public boolean isLeader() {
                return leader[0];
            }

            @Override
            public Flux<Boolean> leadership() {
                return changes.asFlux();
            }
        };
        WorkspaceIdleSweeper sweeper = sweeper(election, AFTER);
        assertThat(sweeper.sweep(NOW).block()).isZero();
        Mockito.verifyNoInteractions(this.repository, this.manager);

        leader[0] = true;
        assertThat(sweeper.sweep(NOW).block()).isEqualTo(2L);
    }
}
