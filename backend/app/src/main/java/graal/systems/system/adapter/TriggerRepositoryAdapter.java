// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.adapter;

import graal.systems.core.Tenant;
import graal.systems.system.Trigger;
import graal.systems.system.TriggerEvent;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;
import java.util.Set;

/**
 * Event triggers and their memory of events seen (2026-10-10, F3.11):
 * {@code s_system.run_trigger}, {@code s_system.run_trigger_event}. The secret of a webhook arrives here
 * SEALED (the manager seals it) and leaves sealed: the adapter never sees it in clear text.
 */
public interface TriggerRepositoryAdapter {

    Mono<Trigger> create(Tenant tenant, Trigger trigger, String sealedSecret);

    /** Another bucket or prefix takes a new baseline, so that the files already there start nothing. */
    Mono<Trigger> update(Tenant tenant, Trigger trigger);

    Mono<Void> updateSecret(Tenant tenant, String triggerId, String sealedSecret, Instant now);

    /**
     * The files of {@code scanned} present at this round are all recorded. Nothing if its source or prefix were edited
     * meanwhile: the new ones are still to be read.
     */
    Mono<Void> markBaselined(String tenantId, Trigger scanned, Instant now);

    /** When files were last recorded as already there ({@link TriggerEvent#BASELINE}); empty if none ever was. */
    Mono<Instant> lastBaseline(String tenantId, String triggerId);

    /** Whether the trigger is still the one that was read: enabled, neither edited nor deleted since. */
    Mono<Boolean> isUnchanged(String tenantId, Trigger read);

    Mono<Void> delete(Tenant tenant, String triggerId);

    /** In ITS tenant; empty otherwise. */
    Mono<Trigger> find(Tenant tenant, String triggerId);

    /** By its id alone, all tenants together: for the public webhook, which has no tenant. */
    Mono<TenantTrigger> findAnyTenant(String triggerId);

    Flux<Trigger> findByProject(Tenant tenant, String projectId);

    /** The ACTIVE triggers of a type that listen to a source, in a tenant. */
    Flux<Trigger> findBySource(Tenant tenant, String type, String sourceKind, String sourceId);

    /**
     * The ACTIVE triggers of a type, all tenants together (the prefix sensor): at most {@code limit}, in id order,
     * after {@code afterId} ({@code ""} for the first page).
     */
    Flux<TenantTrigger> findEnabled(String type, String afterId, int limit);

    /** The SEALED secret of a trigger. */
    Mono<String> sealedSecret(String tenantId, String triggerId);

    /**
     * Records an event: {@code insert … on conflict do nothing}. True if THIS caller wrote it
     * (it alone launches the run), false if it had already been seen.
     */
    Mono<Boolean> remember(TriggerEvent event);

    /** Which of these event keys are already recorded for the trigger, in one statement. */
    Mono<Set<String>> knownEvents(String tenantId, String triggerId, List<String> eventKeys);

    /** {@link #remember} for many events of one trigger and one status, in one statement. */
    Mono<Void> rememberAll(String tenantId, String triggerId, List<String> eventKeys, String status, Instant created);

    /**
     * Keeps ONE row for the current failure of the sensor: the same cause is updated, another cause replaces it.
     * The event key starts with {@link TriggerEvent#SENSOR_PREFIX}.
     */
    Mono<Void> reportSensorFailure(TriggerEvent failure);

    /** The sensor works: its failure row goes. */
    Mono<Void> clearSensorFailure(String tenantId, String triggerId);

    Mono<Void> markEvent(String triggerId, String eventKey, String status, String runId, String detail, Instant now);

    /** The last events of a trigger, most recent first. */
    Flux<TriggerEvent> events(String tenantId, String triggerId, int limit);

    /** A trigger and its tenant. */
    record TenantTrigger(String tenantId, Trigger trigger) {
    }
}
