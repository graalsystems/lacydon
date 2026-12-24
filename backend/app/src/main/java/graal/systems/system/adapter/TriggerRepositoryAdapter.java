// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.adapter;

import graal.systems.core.Tenant;
import graal.systems.system.Trigger;
import graal.systems.system.TriggerEvent;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;

/**
 * Event triggers and their memory of events seen (2026-10-10, F3.11):
 * {@code s_system.run_trigger}, {@code s_system.run_trigger_event}. The secret of a webhook arrives here
 * SEALED (the manager seals it) and leaves sealed: the adapter never sees it in clear text.
 */
public interface TriggerRepositoryAdapter {

    Mono<Trigger> create(Tenant tenant, Trigger trigger, String sealedSecret);

    Mono<Trigger> update(Tenant tenant, Trigger trigger);

    Mono<Void> updateSecret(Tenant tenant, String triggerId, String sealedSecret, Instant now);

    Mono<Void> markBaselined(String tenantId, String triggerId, Instant now);

    Mono<Void> delete(Tenant tenant, String triggerId);

    /** In ITS tenant; empty otherwise. */
    Mono<Trigger> find(Tenant tenant, String triggerId);

    /** By its id alone, all tenants together: for the public webhook, which has no tenant. */
    Mono<TenantTrigger> findAnyTenant(String triggerId);

    Flux<Trigger> findByProject(Tenant tenant, String projectId);

    /** The ACTIVE triggers of a type that listen to a source, in a tenant. */
    Flux<Trigger> findBySource(Tenant tenant, String type, String sourceKind, String sourceId);

    /** The ACTIVE triggers of a type, all tenants together (the prefix sensor). */
    Flux<TenantTrigger> findEnabled(String type, int limit);

    /** The SEALED secret of a trigger. */
    Mono<String> sealedSecret(String tenantId, String triggerId);

    /**
     * Records an event: {@code insert … on conflict do nothing}. True if THIS caller wrote it
     * (it alone launches the run), false if it had already been seen.
     */
    Mono<Boolean> remember(TriggerEvent event);

    Mono<Void> markEvent(String triggerId, String eventKey, String status, String runId, String detail, Instant now);

    /** The last events of a trigger, most recent first. */
    Flux<TriggerEvent> events(String tenantId, String triggerId, int limit);

    /** A trigger and its tenant. */
    record TenantTrigger(String tenantId, Trigger trigger) {
    }
}
