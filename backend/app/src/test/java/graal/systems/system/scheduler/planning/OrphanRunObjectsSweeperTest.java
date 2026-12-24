package graal.systems.system.scheduler.planning;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.FeatureDisabledException;
import graal.systems.core.Tenant;
import graal.systems.jdbc.cluster.LeaderElection;
import graal.systems.system.adapter.JobSchedulerAdapter;
import graal.systems.system.adapter.TenantRegistryAdapter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The PERIODIC cleanup of orphaned objects (2026-11-25, debt of lot K4 of ADR 0114): each tenant, on the
 * leader only, under the tenant's system identity; a failing tenant does not stop the others; disabled by
 * a zero {@code interval}.
 */
class OrphanRunObjectsSweeperTest {

    private static Tenant tenant(String id) {
        Tenant t = new Tenant();
        t.setId(id);
        return t;
    }

    @SuppressWarnings("unchecked")
    private static OrphanRunObjectsSweeper sweeper(JobSchedulerAdapter adapter, boolean leader, Duration interval, Tenant... tenants) {
        TenantRegistryAdapter registry = mock(TenantRegistryAdapter.class);
        when(registry.findTenants()).thenReturn(Flux.just(tenants));
        ObjectProvider<JobSchedulerAdapter> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(adapter);
        LeaderElection election = mock(LeaderElection.class);
        when(election.isLeader()).thenReturn(leader);
        return new OrphanRunObjectsSweeper(registry, provider, election, interval, "");
    }

    @Test
    @DisplayName("leader: every tenant is swept, under the SYSTEM identity; a failing tenant does not stop the others")
    void everyTenantIsSweptOnTheLeader() {
        JobSchedulerAdapter adapter = mock(JobSchedulerAdapter.class);
        List<String> seen = new CopyOnWriteArrayList<>();
        when(adapter.cleanTarget(any(), any())).thenAnswer(inv -> {
            Tenant t = inv.getArgument(0);
            return org.springframework.security.core.context.ReactiveSecurityContextHolder.getContext()
                    .map(ctx -> ctx.getAuthentication())
                    .doOnNext(a -> seen.add(t.getId() + ":" + (graal.systems.core.SystemAuthentications.isSystem(a) ? "system" : a.getClass().getSimpleName())))
                    .then("b".equals(t.getId()) ? Mono.<Void>error(new IllegalStateException("silent target")) : Mono.<Void>empty());
        });
        Long n = sweeper(adapter, true, Duration.ofHours(6), tenant("a"), tenant("b"), tenant("c")).sweep().block(Duration.ofSeconds(5));
        assertThat(n).isEqualTo(2L);
        assertThat(seen).containsExactly("a:system", "b:system", "c:system");
    }

    @Test
    @DisplayName("not the leader, or disabled (PT0S): nothing; scheduler disabled (501): nothing, without error")
    void nothingOffTheLeaderOrWhenCut() {
        JobSchedulerAdapter adapter = mock(JobSchedulerAdapter.class);
        assertThat(sweeper(adapter, false, Duration.ofHours(6), tenant("a")).sweep().block()).isZero();
        OrphanRunObjectsSweeper cut = sweeper(adapter, true, Duration.ZERO, tenant("a"));
        assertThat(cut.enabled()).isFalse();
        assertThat(cut.sweep().block()).isZero();
        cut.start();
        assertThat(cut.isRunning()).isFalse();
        verify(adapter, never()).cleanTarget(any(), any());

        when(adapter.cleanTarget(any(), any())).thenReturn(Mono.error(new FeatureDisabledException("kubernetes-scheduler")));
        assertThat(sweeper(adapter, true, Duration.ofHours(6), tenant("a"), tenant("b")).sweep().block()).isZero();
    }

    /**
     * K4 security review (2026-11-25, MAJOR): a candidate (job or run unknown in the database) is only deleted if it was
     * ALREADY unknown at the leader's previous pass. The fake scheduler submits its current candidates and records those
     * the memory confirms (those it would delete).
     */
    @Test
    @DisplayName("two passes: unknown on the first pass only → never deleted; unknown twice in a row → deleted; not the leader, the memory is emptied")
    void aCandidateIsDeletedOnlyWhenUnknownOnTwoSuccessivePasses() {
        java.util.concurrent.atomic.AtomicReference<List<String>> candidates = new java.util.concurrent.atomic.AtomicReference<>(List.of());
        List<String> deleted = new CopyOnWriteArrayList<>();
        JobSchedulerAdapter adapter = mock(JobSchedulerAdapter.class);
        when(adapter.cleanTarget(any(), any())).thenAnswer(inv -> {
            java.util.function.Predicate<String> confirmed = inv.getArgument(1);
            return Mono.fromRunnable(() -> candidates.get().stream().filter(confirmed).forEach(deleted::add));
        });
        java.util.concurrent.atomic.AtomicBoolean leader = new java.util.concurrent.atomic.AtomicBoolean(true);
        TenantRegistryAdapter registry = mock(TenantRegistryAdapter.class);
        when(registry.findTenants()).thenAnswer(inv -> Flux.just(tenant("a")));
        @SuppressWarnings("unchecked")
        ObjectProvider<JobSchedulerAdapter> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(adapter);
        LeaderElection election = mock(LeaderElection.class);
        when(election.isLeader()).thenAnswer(inv -> leader.get());
        OrphanRunObjectsSweeper sweeper = new OrphanRunObjectsSweeper(registry, provider, election, Duration.ofHours(6), "");

        // The "late" run: unknown at pass 1 (its transaction was not committed), known at pass 2.
        candidates.set(List.of("a/ns/job/run-tardif", "a/ns/job/run-orphan"));
        sweeper.sweep().block(Duration.ofSeconds(5));
        assertThat(deleted).as("first pass: nothing").isEmpty();
        candidates.set(List.of("a/ns/job/run-orphan"));
        sweeper.sweep().block(Duration.ofSeconds(5));
        assertThat(deleted).as("second pass: the orphan only").containsExactly("a/ns/job/run-orphan");
        // Seen unknown again at pass 3 only (not at 2): not yet.
        candidates.set(List.of("a/ns/job/run-tardif"));
        sweeper.sweep().block(Duration.ofSeconds(5));
        assertThat(deleted).containsExactly("a/ns/job/run-orphan");

        // Off leader, the memory empties: the next leader starts over at one pass.
        candidates.set(List.of("a/ns/job/run-x"));
        sweeper.sweep().block(Duration.ofSeconds(5));
        leader.set(false);
        sweeper.sweep().block(Duration.ofSeconds(5));
        leader.set(true);
        sweeper.sweep().block(Duration.ofSeconds(5));
        assertThat(deleted).as("memory emptied when not leader").doesNotContain("a/ns/job/run-x");
        sweeper.sweep().block(Duration.ofSeconds(5));
        assertThat(deleted).contains("a/ns/job/run-x");
    }
}
