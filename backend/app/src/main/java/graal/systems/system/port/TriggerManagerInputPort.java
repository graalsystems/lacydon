// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.port;

import graal.systems.core.Tenant;
import graal.systems.system.Trigger;
import graal.systems.system.TriggerEvent;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;

/** Les déclencheurs sur événement (2026-10-10, registre F3.11, ADR 0046). */
public interface TriggerManagerInputPort {

    Mono<Trigger> createTrigger(Tenant tenant, String projectId, Trigger trigger);

    Flux<Trigger> findTriggers(Tenant tenant, String projectId);

    Mono<Trigger> findTrigger(Tenant tenant, String triggerId);

    Mono<Trigger> updateTrigger(Tenant tenant, Trigger old, Trigger updated);

    Mono<Trigger> deleteTrigger(Tenant tenant, String triggerId);

    /** Nouveau secret d'un webhook, rendu EN CLAIR une seule fois ; l'ancien est refusé aussitôt. */
    Mono<Trigger> rotateSecret(Tenant tenant, String triggerId);

    Flux<TriggerEvent> findEvents(Tenant tenant, String triggerId);

    /**
     * La fin d'un run d'une source (appelé par {@code EventManager}, une fois par événement de fin) :
     * lance la cible de chaque déclencheur {@code run_completed} qui l'écoute.
     */
    Mono<Void> onRunFinished(Tenant tenant, String sourceKind, String sourceId, String runId, String status, int depth);

    /**
     * Un appel du webhook public, SANS jeton : vérifie la signature HMAC-SHA256 de {@code timestamp + "." + body}
     * et la fraîcheur de l'horodatage, puis lance la cible. Rend l'événement (statut {@code fired}, ou
     * l'événement déjà vu pour une livraison rejouée).
     */
    Mono<TriggerEvent> hook(String triggerId, String timestamp, String signature, String delivery, byte[] body);

    /** Un tour du capteur de préfixe (réplique leader) : les objets ARRIVÉS depuis le tour précédent. */
    Flux<TriggerEvent> scanObjects(Instant now);
}
