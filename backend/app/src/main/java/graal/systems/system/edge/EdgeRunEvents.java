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
 * Le statut d'un run de device agent, posé par {@code EventManager} sous l'authentification SYSTÈME
 * (seul l'appel interne de la plateforme écrit un événement de run), avec les métadonnées qu'il attend
 * ({@code job_id}, {@code project_id}, {@code status}) : mêmes effets que {@code RunEventWatcher.emit}
 * (résultats, artefacts, notifications, déclencheurs), et la garde des transitions d'{@code EventManager}.
 */
@Slf4j
public class EdgeRunEvents {

    /** Raisons d'échec posées par la plateforme (protocole §4.2). */
    public static final String RUN_REJECTED = "RUN_REJECTED";
    public static final String RUN_EXPIRED = "RUN_EXPIRED";
    /** Le device a été supprimé (révoqué) avant la fin du run (dette 61). */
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
     * @param type   le type d'événement graal ({@code started}, {@code complete}, {@code failed}, {@code killed})
     * @param status le statut du run ({@code running}, {@code complete}, {@code failed}, {@code killed})
     */
    public Mono<Event> emit(String tenantId, String deviceId, EdgeStore.RunRef run, String type, String status, String message,
                            Instant at, Map<String, Object> extra) {
        return this.tenants.findTenantById(tenantId)
                .switchIfEmpty(Mono.defer(() -> {
                    log.warn("Edge : locataire {} inconnu, événement {} du run {} ignoré", tenantId, type, run.runId());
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
                .doOnNext(e -> log.info("Run {}/{} (device {}) : {} → statut {}", run.jobId(), run.runId(), deviceId, type, status));
    }

    /** Le run échoue, raison nommée ({@link #RUN_REJECTED}, {@link #RUN_EXPIRED}, {@link #DEVICE_REVOKED}). */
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
