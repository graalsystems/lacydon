// SPDX-License-Identifier: Apache-2.0
package graal.systems.iam.domain;

import graal.systems.core.Tenant;
import graal.systems.iam.adapter.RoleRepositoryAdapter;
import graal.systems.iam.adapter.TenantRegistryAdapter;
import graal.systems.jdbc.cluster.LeaderElection;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class AssignmentExpirySweeperTest {

    private static final Instant T1 = Instant.parse("2026-01-01T00:00:00Z");
    private static final Instant T2 = T1.plusSeconds(60);
    private static final Instant T3 = T2.plusSeconds(60);

    private final RoleRepositoryAdapter assignments = mock(RoleRepositoryAdapter.class);
    private final TenantRegistryAdapter tenants = mock(TenantRegistryAdapter.class);
    private final MfaPolicyManager mfa = mock(MfaPolicyManager.class);
    private final AtomicBoolean leader = new AtomicBoolean(true);

    private AssignmentExpirySweeper sweeper(int retentionDays) {
        LeaderElection election = mock(LeaderElection.class);
        when(election.isLeader()).thenAnswer(call -> this.leader.get());
        return new AssignmentExpirySweeper(this.assignments, this.tenants, this.mfa, election, Duration.ofMinutes(1), retentionDays);
    }

    @Test
    @DisplayName("outside the leader, nothing is read")
    void onlyTheLeaderSweeps() {
        this.leader.set(false);
        sweeper(90).sweep().block();
        verifyNoInteractions(this.assignments, this.tenants, this.mfa);
    }

    @Test
    @DisplayName("an expired administrator resyncs its tenant; a failure is retried, the next pass starts where this one ended")
    void resyncsAndRetries() {
        Tenant tenant = new Tenant();
        tenant.setId("t");
        when(this.assignments.databaseNow()).thenReturn(Mono.just(T1), Mono.just(T2), Mono.just(T3));
        when(this.assignments.findTenantsWithAdministratorExpired(Instant.EPOCH, T1)).thenReturn(Flux.just("t"));
        when(this.assignments.findTenantsWithAdministratorExpired(T1, T2)).thenReturn(Flux.empty());
        when(this.assignments.findTenantsWithAdministratorExpired(T2, T3)).thenReturn(Flux.empty());
        when(this.assignments.deleteRoleAssignmentsExpiredBefore(any())).thenReturn(Mono.just(1L));
        when(this.tenants.findTenantById("t")).thenReturn(Mono.just(tenant));
        when(this.mfa.applyToAdministrators(tenant)).thenReturn(Mono.error(new IllegalStateException("down")), Mono.empty());

        AssignmentExpirySweeper sweeper = sweeper(90);
        sweeper.sweep().block();
        sweeper.sweep().block();
        sweeper.sweep().block();

        verify(this.mfa, times(2)).applyToAdministrators(tenant);
        verify(this.assignments).deleteRoleAssignmentsExpiredBefore(T1.minus(Duration.ofDays(90)));
    }

    @Test
    @DisplayName("retention 0 keeps the expired rows")
    void retentionZeroNeverPurges() {
        when(this.assignments.databaseNow()).thenReturn(Mono.just(T1));
        when(this.assignments.findTenantsWithAdministratorExpired(Instant.EPOCH, T1)).thenReturn(Flux.empty());
        sweeper(0).sweep().block();
        verify(this.assignments, times(0)).deleteRoleAssignmentsExpiredBefore(any());
    }
}
