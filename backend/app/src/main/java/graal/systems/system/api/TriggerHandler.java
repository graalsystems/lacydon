// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.api;

import graal.systems.core.InternalException;
import graal.systems.rest.JsonUtils;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.Trigger;
import graal.systems.system.TriggerEvent;
import graal.systems.system.api.common.TenantWebArgumentResolver;
import graal.systems.system.port.TriggerManagerInputPort;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Les déclencheurs sur événement (2026-10-10, F3.11, ADR 0046) : CRUD sous le droit de lancer la
 * cible, journal des événements, rotation du secret, et le webhook PUBLIC signé.
 *
 * <p>Ordre des contrôles : le déclencheur est lu sous son droit AVANT que le corps d'un PATCH ne soit
 * lu ; à la création, le droit porte sur le projet (ou la cible nommée) et la validation du contenu
 * vient après lui, dans {@code TriggerManager} ({@code RightBeforeValidationTest}).
 */
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class TriggerHandler {

    /** Le corps d'un appel de webhook est borné : au-delà, 413. */
    static final int MAX_HOOK_BODY = 64 * 1024;
    static final Set<String> NOT_FOUND = Set.of("TRIGGER_NOT_FOUND", "PROJECT_NOT_FOUND");

    private final TriggerManagerInputPort triggerManagerInputPort;
    private final TenantWebArgumentResolver tenantWebArgumentResolver;
    private final ObjectMapper objectMapper;

    static Mono<ServerResponse> errors(InternalException e) {
        if (e.getError() != null && NOT_FOUND.contains(e.getError().getCode())) {
            return ServerResponse.status(HttpStatus.NOT_FOUND).contentType(Constants.DATA_ERROR).bodyValue(e.getError());
        }
        return Mono.error(e);
    }

    private static Mono<ServerResponse> notFound(String triggerId) {
        return ServerResponse.status(HttpStatus.NOT_FOUND).contentType(Constants.DATA_ERROR)
                .bodyValue(StandardErrorCodes.TRIGGER_NOT_FOUND.getError(triggerId));
    }

    public Mono<ServerResponse> createTrigger(ServerRequest request) {
        String projectId = request.pathVariable("project_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> request.bodyToMono(Trigger.class)
                        .defaultIfEmpty(new Trigger())
                        .flatMap(body -> this.triggerManagerInputPort.createTrigger(tenant, projectId, body)))
                .flatMap(t -> ServerResponse.created(request.uriBuilder().replacePath(Constants.V1 + "/triggers/" + t.getId()).build())
                        .contentType(MediaType.APPLICATION_JSON).bodyValue(t))
                .onErrorResume(InternalException.class, TriggerHandler::errors);
    }

    public Mono<ServerResponse> findTriggers(ServerRequest request) {
        String projectId = request.pathVariable("project_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.triggerManagerInputPort.findTriggers(tenant, projectId).collectList())
                .flatMap(list -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValue(list));
    }

    public Mono<ServerResponse> findTrigger(ServerRequest request) {
        String triggerId = request.pathVariable("trigger_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.triggerManagerInputPort.findTrigger(tenant, triggerId))
                .flatMap(t -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValue(t))
                .switchIfEmpty(Mono.defer(() -> notFound(triggerId)));
    }

    public Mono<ServerResponse> updateTrigger(ServerRequest request) {
        String triggerId = request.pathVariable("trigger_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.triggerManagerInputPort.findTrigger(tenant, triggerId)
                        .flatMap(old -> request.bodyToMono(JsonNode.class)
                                .map(JsonUtils::toJsonPatch)
                                .map(patch -> JsonUtils.applyPatch(this.objectMapper, patch, old, Trigger.class))
                                .flatMap(updated -> this.triggerManagerInputPort.updateTrigger(tenant, old, updated))
                                .flatMap(t -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValue(t))))
                .switchIfEmpty(Mono.defer(() -> notFound(triggerId)))
                .onErrorResume(InternalException.class, TriggerHandler::errors);
    }

    public Mono<ServerResponse> deleteTrigger(ServerRequest request) {
        String triggerId = request.pathVariable("trigger_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.triggerManagerInputPort.deleteTrigger(tenant, triggerId))
                .flatMap(t -> ServerResponse.accepted().build())
                .onErrorResume(InternalException.class, TriggerHandler::errors);
    }

    public Mono<ServerResponse> rotateSecret(ServerRequest request) {
        String triggerId = request.pathVariable("trigger_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.triggerManagerInputPort.rotateSecret(tenant, triggerId))
                .flatMap(t -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValue(t))
                .onErrorResume(InternalException.class, TriggerHandler::errors);
    }

    public Mono<ServerResponse> findEvents(ServerRequest request) {
        String triggerId = request.pathVariable("trigger_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.triggerManagerInputPort.findEvents(tenant, triggerId).map(TriggerHandler::event).collectList())
                .flatMap(list -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValue(list))
                .onErrorResume(InternalException.class, TriggerHandler::errors);
    }

    static Map<String, Object> event(TriggerEvent e) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("event_key", e.eventKey());
        out.put("status", e.status());
        if (e.runId() != null) {
            out.put("run_id", e.runId());
        }
        if (e.detail() != null) {
            out.put("detail", e.detail());
        }
        if (e.created() != null) {
            out.put("created", e.created().toString());
        }
        return out;
    }

    /**
     * {@code POST /api/v1/triggers/{trigger_id}/hooks}, SANS jeton : la signature est le contrôle
     * (ADR 0046). 202 et l'événement s'il est neuf, 200 s'il était déjà reçu (livraison rejouée) ;
     * 401 uniforme pour TOUTE raison de refus ; 413 au-delà de 64 Kio.
     */
    public Mono<ServerResponse> hook(ServerRequest request) {
        String triggerId = request.pathVariable("trigger_id");
        String timestamp = request.headers().firstHeader("X-Graal-Timestamp");
        String signature = request.headers().firstHeader("X-Graal-Signature");
        String delivery = request.headers().firstHeader("X-Graal-Delivery");
        return DataBufferUtils.join(request.bodyToFlux(DataBuffer.class), MAX_HOOK_BODY)
                .map(buffer -> {
                    byte[] bytes = new byte[buffer.readableByteCount()];
                    buffer.read(bytes);
                    DataBufferUtils.release(buffer);
                    return bytes;
                })
                .defaultIfEmpty(new byte[0])
                .flatMap(body -> this.triggerManagerInputPort.hook(triggerId, timestamp, signature, delivery, body))
                .flatMap(e -> (TriggerEvent.DUPLICATE.equals(e.status()) ? ServerResponse.ok() : ServerResponse.accepted())
                        .contentType(MediaType.APPLICATION_JSON).bodyValue(event(e)))
                .onErrorResume(DataBufferLimitException.class, e -> ServerResponse.status(HttpStatus.PAYLOAD_TOO_LARGE).build())
                .onErrorResume(InternalException.class, e -> "TRIGGER_SIGNATURE_INVALID".equals(e.getError() == null ? null : e.getError().getCode())
                        ? ServerResponse.status(HttpStatus.UNAUTHORIZED).contentType(Constants.DATA_ERROR).bodyValue(e.getError())
                        : Mono.error(e));
    }
}
