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
 * Le ménage PÉRIODIQUE des objets orphelins (2026-11-25, dette du lot K4 de l'ADR 0114) : chaque locataire, sur le
 * leader seulement, sous l'identité système du locataire ; un locataire en échec n'arrête pas les autres ; coupé par
 * {@code interval} nul.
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
    @DisplayName("leader : chaque locataire est balayé, sous l'identité SYSTÈME ; un locataire en échec n'arrête pas les autres")
    void everyTenantIsSweptOnTheLeader() {
        JobSchedulerAdapter adapter = mock(JobSchedulerAdapter.class);
        List<String> seen = new CopyOnWriteArrayList<>();
        when(adapter.cleanTarget(any(), any())).thenAnswer(inv -> {
            Tenant t = inv.getArgument(0);
            return org.springframework.security.core.context.ReactiveSecurityContextHolder.getContext()
                    .map(ctx -> ctx.getAuthentication())
                    .doOnNext(a -> seen.add(t.getId() + ":" + (graal.systems.core.SystemAuthentications.isSystem(a) ? "system" : a.getClass().getSimpleName())))
                    .then("b".equals(t.getId()) ? Mono.<Void>error(new IllegalStateException("cible muette")) : Mono.<Void>empty());
        });
        Long n = sweeper(adapter, true, Duration.ofHours(6), tenant("a"), tenant("b"), tenant("c")).sweep().block(Duration.ofSeconds(5));
        assertThat(n).isEqualTo(2L);
        assertThat(seen).containsExactly("a:system", "b:system", "c:system");
    }

    @Test
    @DisplayName("hors du leader, ou coupé (PT0S) : rien ; ordonnanceur coupé (501) : rien, sans erreur")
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
     * Revue sécurité de K4 (2026-11-25, MAJEUR) : un candidat (job ou run inconnu en base) n'est supprimé que s'il était
     * DÉJÀ inconnu au passage précédent du leader. Le faux ordonnanceur soumet ses candidats courants et note ceux que la
     * mémoire confirme (ceux qu'il supprimerait).
     */
    @Test
    @DisplayName("deux passages : inconnu au premier passage seulement → jamais supprimé ; inconnu deux fois de suite → supprimé ; hors leader, la mémoire se vide")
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

        // Le run « tardif » : inconnu au passage 1 (sa transaction n'était pas validée), connu au passage 2.
        candidates.set(List.of("a/ns/job/run-tardif", "a/ns/job/run-orphelin"));
        sweeper.sweep().block(Duration.ofSeconds(5));
        assertThat(deleted).as("premier passage : rien").isEmpty();
        candidates.set(List.of("a/ns/job/run-orphelin"));
        sweeper.sweep().block(Duration.ofSeconds(5));
        assertThat(deleted).as("deuxième passage : l'orphelin seul").containsExactly("a/ns/job/run-orphelin");
        // Revu inconnu au passage 3 seulement (pas au 2) : pas encore.
        candidates.set(List.of("a/ns/job/run-tardif"));
        sweeper.sweep().block(Duration.ofSeconds(5));
        assertThat(deleted).containsExactly("a/ns/job/run-orphelin");

        // Hors leader, la mémoire se vide : le leader suivant recommence à un passage.
        candidates.set(List.of("a/ns/job/run-x"));
        sweeper.sweep().block(Duration.ofSeconds(5));
        leader.set(false);
        sweeper.sweep().block(Duration.ofSeconds(5));
        leader.set(true);
        sweeper.sweep().block(Duration.ofSeconds(5));
        assertThat(deleted).as("mémoire vidée hors leader").doesNotContain("a/ns/job/run-x");
        sweeper.sweep().block(Duration.ofSeconds(5));
        assertThat(deleted).contains("a/ns/job/run-x");
    }
}
