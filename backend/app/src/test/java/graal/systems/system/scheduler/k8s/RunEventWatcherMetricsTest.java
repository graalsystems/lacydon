package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.jdbc.cluster.LeaderElection;
import graal.systems.jdbc.cluster.LocalReplicaBus;
import graal.systems.k8s.KubernetesClientFactory;
import graal.systems.k8s.NamespaceUtils;
import graal.systems.system.Event;
import graal.systems.system.adapter.InfrastructureRepositoryAdapter;
import graal.systems.system.adapter.TenantRegistryAdapter;
import graal.systems.system.port.EventManagerInputPort;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import reactor.core.publisher.Mono;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * {@code graal.run.watcher.events{outcome}} et {@code graal.run.watcher.watches} : l'événement remis au
 * gestionnaire est {@code applied} (inséré), {@code duplicate} (déjà traité : contrainte d'unicité) ou
 * {@code error}. Aucun run ni locataire en tag.
 */
class RunEventWatcherMetricsTest {

    @Test
    @DisplayName("applied, duplicate, error : une issue par événement remis ; la jauge des watches vaut 0 sans leader")
    void eachEmittedEventHasAnOutcome() {
        TenantRegistryAdapter tenants = Mockito.mock(TenantRegistryAdapter.class);
        Tenant acme = new Tenant();
        acme.setId("acme");
        when(tenants.findTenantById("acme")).thenReturn(Mono.just(acme));
        when(tenants.findTenantById("inconnu")).thenReturn(Mono.empty());
        EventManagerInputPort events = Mockito.mock(EventManagerInputPort.class);
        when(events.createEventForObjectTypeAndId(any(), any()))
                .thenReturn(Mono.just(new Event()))
                .thenReturn(Mono.empty())
                .thenReturn(Mono.error(new IllegalStateException("base indisponible")));
        RunEventWatcher watcher = new RunEventWatcher(Mockito.mock(KubernetesClientFactory.class), Mockito.mock(NamespaceUtils.class),
                tenants, Mockito.mock(InfrastructureRepositoryAdapter.class), events, LeaderElection.ALWAYS, new LocalReplicaBus(),
                true, 60, "", true);
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        watcher.setMeterRegistry(registry);

        Instant at = Instant.parse("2026-10-19T10:00:00Z");
        watcher.emit("acme", "p1", "j1", "r1", "complete", "Done!", "complete", at, null);
        watcher.emit("acme", "p1", "j1", "r1", "complete", "Done!", "complete", at, null);
        watcher.emit("acme", "p1", "j1", "r1", "complete", "Done!", "complete", at, null);
        watcher.emit("inconnu", "p1", "j1", "r2", "started", "Run just started!", "running", at, null);

        assertThat(registry.get("graal.run.watcher.events").tag("outcome", "applied").counter().count()).isEqualTo(1);
        assertThat(registry.get("graal.run.watcher.events").tag("outcome", "duplicate").counter().count()).isEqualTo(1);
        assertThat(registry.get("graal.run.watcher.events").tag("outcome", "error").counter().count()).isEqualTo(2);
        assertThat(registry.get("graal.run.watcher.watches").gauge().value()).isZero();
        assertThat(registry.getMeters()).allSatisfy(m -> assertThat(m.getId().getTags())
                .extracting(t -> t.getKey()).allMatch(k -> k.equals("outcome")));
    }
}
