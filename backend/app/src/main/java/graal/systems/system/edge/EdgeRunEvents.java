package graal.systems.system.edge;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Metadata;
import graal.systems.core.SystemAuthentications;
import graal.systems.system.Event;
import graal.systems.system.adapter.TenantRegistryAdapter;
import graal.systems.system.port.EventManagerInputPort;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.Map;

/**
 * The status of an agent device run, set by {@code EventManager} under SYSTEM authentication
 * (only the platform's internal call writes a run event), with the metadata it expects
 * ({@code job_id}, {@code project_id}, {@code status}): same effects as {@code RunEventWatcher.emit}
 * (results, artifacts, notifications, triggers), and {@code EventManager}'s transition guard.
 */
@Slf4j
public class EdgeRunEvents {

    /** Failure reasons set by the platform (protocol §4.2). */
    public static final String RUN_REJECTED = "RUN_REJECTED";
    public static final String RUN_EXPIRED = "RUN_EXPIRED";
    /** The device was deleted (revoked) before the end of the run (debt 61). */
    public static final String DEVICE_REVOKED = "DEVICE_REVOKED";

    private final EventManagerInputPort events;
    private final TenantRegistryAdapter tenants;
    private final String issuerOrigin;

    public EdgeRunEvents(EventManagerInputPort events, TenantRegistryAdapter tenants, String issuerOrigin) {
        this.events = events;
        this.tenants = tenants;
        this.issuerOrigin = issuerOrigin;
    }

    /**
     * @param type   the graal event type ({@code started}, {@code complete}, {@code failed}, {@code killed})
     * @param status the run status ({@code running}, {@code complete}, {@code failed}, {@code killed})
     */
    public Mono<Event> emit(String tenantId, String deviceId, EdgeStore.RunRef run, String type, String status, String message,
                            Instant at, Map<String, Object> extra) {
        return this.tenants.findTenantById(tenantId)
                .switchIfEmpty(Mono.defer(() -> {
                    log.warn("Edge: unknown tenant {}, event {} of run {} ignored", tenantId, type, run.runId());
                    return Mono.empty();
                }))
                .flatMap(tenant -> {
                    Event event = new Event();
                    event.setTenantId(tenantId);
                    event.setObjectType("run");
                    event.setObjectId(run.runId());
                    event.setType(type);
                    event.setMessage(message);
                    event.setAt(at);
                    Metadata metadata = new Metadata();
                    metadata.set("project_id", run.projectId());
                    metadata.set("job_id", run.jobId());
                    metadata.set("status", status);
                    metadata.set("device_id", deviceId);
                    if (extra != null) {
                        extra.forEach((k, v) -> {
                            if (v != null) {
                                metadata.set(k, v);
                            }
                        });
                    }
                    event.setMetadata(metadata);
                    return SystemAuthentications.runAsSystem(this.events.createEventForObjectTypeAndId(tenant, event), tenantId, this.issuerOrigin);
                })
                .doOnNext(e -> log.info("Run {}/{} (device {}): {} → status {}", run.jobId(), run.runId(), deviceId, type, status));
    }

    /** The run fails, explicit reason ({@link #RUN_REJECTED}, {@link #RUN_EXPIRED}, {@link #DEVICE_REVOKED}). */
    public Mono<Event> fail(String tenantId, String deviceId, EdgeStore.RunRef run, String reason, String detail, Instant at) {
        String message = RUN_EXPIRED.equals(reason)
                ? "The device did not start the run before its deadline (not_after)"
                : DEVICE_REVOKED.equals(reason)
                ? "The device was revoked (deleted) before the run finished"
                : "The device refused the run" + (detail == null || detail.isBlank() ? "" : ": " + detail);
        return emit(tenantId, deviceId, run, "failed", "failed", message, at,
                detail == null ? Map.of("reason", reason) : Map.of("reason", reason, "detail", detail));
    }
}
