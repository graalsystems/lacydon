// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.port;

import graal.systems.core.Tenant;
import graal.systems.system.Trigger;
import graal.systems.system.TriggerEvent;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;

/** Event triggers (2026-10-10, register F3.11, ADR 0046). */
public interface TriggerManagerInputPort {

    Mono<Trigger> createTrigger(Tenant tenant, String projectId, Trigger trigger);

    Flux<Trigger> findTriggers(Tenant tenant, String projectId);

    Mono<Trigger> findTrigger(Tenant tenant, String triggerId);

    Mono<Trigger> updateTrigger(Tenant tenant, Trigger old, Trigger updated);

    Mono<Trigger> deleteTrigger(Tenant tenant, String triggerId);

    /** New secret of a webhook, returned IN CLEAR only once; the old one is refused at once. */
    Mono<Trigger> rotateSecret(Tenant tenant, String triggerId);

    Flux<TriggerEvent> findEvents(Tenant tenant, String triggerId);

    /**
     * The end of a source run (called by {@code EventManager}, once per end event):
     * launches the target of every {@code run_completed} trigger listening to it.
     */
    Mono<Void> onRunFinished(Tenant tenant, String sourceKind, String sourceId, String runId, String status, int depth);

    /**
     * A call to the public webhook, WITHOUT a token: verifies the HMAC-SHA256 signature of {@code timestamp + "."
     * + body} and the freshness of the timestamp, then launches the target. Returns the event (status {@code
     * fired}, or the event already seen for a replayed delivery).
     */
    Mono<TriggerEvent> hook(String triggerId, String timestamp, String signature, String delivery, byte[] body);

    /** One round of the prefix sensor (leader replica): the objects that ARRIVED since the previous round. */
    Flux<TriggerEvent> scanObjects(Instant now);
}
