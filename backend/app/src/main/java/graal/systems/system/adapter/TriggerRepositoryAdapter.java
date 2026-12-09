// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.adapter;

import graal.systems.core.Tenant;
import graal.systems.system.Trigger;
import graal.systems.system.TriggerEvent;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;

/**
 * Les déclencheurs sur événement et leur mémoire des événements vus (2026-10-10, F3.11) :
 * {@code s_system.run_trigger}, {@code s_system.run_trigger_event}. Le secret d'un webhook arrive
 * SCELLÉ ici (le gestionnaire le scelle) et en repart scellé : l'adaptateur ne le voit jamais en clair.
 */
public interface TriggerRepositoryAdapter {

    Mono<Trigger> create(Tenant tenant, Trigger trigger, String sealedSecret);

    Mono<Trigger> update(Tenant tenant, Trigger trigger);

    Mono<Void> updateSecret(Tenant tenant, String triggerId, String sealedSecret, Instant now);

    Mono<Void> markBaselined(String tenantId, String triggerId, Instant now);

    Mono<Void> delete(Tenant tenant, String triggerId);

    /** Dans SON locataire ; vide sinon. */
    Mono<Trigger> find(Tenant tenant, String triggerId);

    /** Par son seul identifiant, tous locataires confondus : pour le webhook public, qui n'a pas de locataire. */
    Mono<TenantTrigger> findAnyTenant(String triggerId);

    Flux<Trigger> findByProject(Tenant tenant, String projectId);

    /** Les déclencheurs ACTIFS d'un type qui écoutent une source, dans un locataire. */
    Flux<Trigger> findBySource(Tenant tenant, String type, String sourceKind, String sourceId);

    /** Les déclencheurs ACTIFS d'un type, tous locataires confondus (le capteur de préfixe). */
    Flux<TenantTrigger> findEnabled(String type, int limit);

    /** Le secret SCELLÉ d'un déclencheur. */
    Mono<String> sealedSecret(String tenantId, String triggerId);

    /**
     * Note un événement : {@code insert … on conflict do nothing}. Vrai si CETTE appelante l'a écrit
     * (elle seule lance le run), faux s'il était déjà vu.
     */
    Mono<Boolean> remember(TriggerEvent event);

    Mono<Void> markEvent(String triggerId, String eventKey, String status, String runId, String detail, Instant now);

    /** Les derniers événements d'un déclencheur, les plus récents d'abord. */
    Flux<TriggerEvent> events(String tenantId, String triggerId, int limit);

    /** Un déclencheur et son locataire. */
    record TenantTrigger(String tenantId, Trigger trigger) {
    }
}
