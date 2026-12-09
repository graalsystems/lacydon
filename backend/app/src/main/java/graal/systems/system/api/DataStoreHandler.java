package graal.systems.system.api;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.SharedErrorCodes;
import graal.systems.rest.JsonUtils;
import graal.systems.rest.PageUtils;
import graal.systems.system.DataStore;
import graal.systems.system.DataStoreEnginePolicy;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.api.common.TenantWebArgumentResolver;
import graal.systems.system.port.DataStoreManagerInputPort;
import graal.systems.system.port.DataStorePolicyInputPort;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Les magasins gérés non SQL ({@code /datastores}) et la politique de leurs moteurs ({@code /datastore-engines},
 * {@code /tenants/{tenantId}/datastore-engines}), ADR 0120. Les droits sont contrôlés par les gestionnaires AVANT la
 * lecture du corps ; un magasin inconnu ou illisible rend 404 {@code DATASTORE_NOT_FOUND}.
 */
@Component
public class DataStoreHandler {

    private final DataStoreManagerInputPort manager;
    private final DataStorePolicyInputPort policies;
    private final TenantWebArgumentResolver tenants;
    private final ObjectMapper objectMapper;
    private final ManagedConnectionLinks managedConnections;

    public DataStoreHandler(DataStoreManagerInputPort manager, DataStorePolicyInputPort policies, TenantWebArgumentResolver tenants,
                            ObjectMapper objectMapper, ManagedConnectionLinks managedConnections) {
        this.manager = manager;
        this.policies = policies;
        this.tenants = tenants;
        this.objectMapper = objectMapper;
        this.managedConnections = managedConnections;
    }

    private static Mono<ServerResponse> notFound(String id) {
        return ServerResponse.status(HttpStatus.NOT_FOUND).contentType(Constants.DATA_ERROR)
                .bodyValue(StandardErrorCodes.DATASTORE_NOT_FOUND.getError(id));
    }

    private static Mono<ServerResponse> ok(Object body) {
        return ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValue(body);
    }

    public Mono<ServerResponse> findDataStores(ServerRequest request) {
        return this.tenants.getTenant(request)
                .flatMap(tenant -> this.manager.findDataStores(tenant, PageUtils.getPageable(request)))
                .flatMap(DataStoreHandler::ok);
    }

    public Mono<ServerResponse> findDataStoreById(ServerRequest request) {
        String id = request.pathVariable("datastore_id");
        return this.tenants.getTenant(request)
                .flatMap(tenant -> this.manager.findDataStoreById(tenant, id)
                        .flatMap(d -> this.managedConnections.named(tenant, d)))
                .flatMap(DataStoreHandler::ok)
                .switchIfEmpty(Mono.defer(() -> notFound(id)));
    }

    /** 201 ; ADR 0108 : après le commit du magasin, sa connexion gérée dans son projet. */
    public Mono<ServerResponse> createDataStore(ServerRequest request) {
        return this.tenants.getTenant(request)
                // Le droit AVANT le corps (revue du 2026-11-14) : sans /datastore/create, 403 — jamais le 400 d'un corps illisible.
                .flatMap(tenant -> this.manager.requireDataStoreCreate(tenant)
                        .then(Mono.defer(() -> request.bodyToMono(DataStore.class)))
                        .switchIfEmpty(Mono.error(() -> StandardErrorCodes.MISSING_PARAMETER.wrapAsException("engine")))
                        .flatMap(d -> this.manager.createDataStore(tenant, d))
                        .flatMap(d -> this.managedConnections.ensure(tenant, d)))
                .flatMap(d -> ServerResponse.created(request.uriBuilder().pathSegment(d.getId()).build())
                        .contentType(MediaType.APPLICATION_JSON)
                        .bodyValue(d));
    }

    /** JSON Patch ; un changement de {@code replication.replicas} vaut mise à l'échelle. Rattaché, détaché : la connexion suit. */
    public Mono<ServerResponse> updateDataStore(ServerRequest request) {
        String id = request.pathVariable("datastore_id");
        return this.tenants.getTenant(request)
                .flatMap(tenant -> this.manager.findDataStoreById(tenant, id)
                        // /datastore/edit AVANT le corps et applyPatch : un lecteur reçoit 403, pas le 400 d'un patch invalide.
                        .flatMap(current -> this.manager.requireDataStoreEdit(tenant, id)
                                .then(Mono.defer(() -> request.bodyToMono(JsonNode.class)))
                                .switchIfEmpty(Mono.error(() -> SharedErrorCodes.INVALID_PATCH.wrapAsException("a JSON patch is required")))
                                .map(JsonUtils::toJsonPatch)
                                .flatMap(patch -> this.manager.updateDataStore(tenant, current,
                                        JsonUtils.applyPatch(this.objectMapper, patch, current, DataStore.class))))
                        .flatMap(d -> this.managedConnections.ensure(tenant, d)))
                .flatMap(DataStoreHandler::ok)
                .switchIfEmpty(Mono.defer(() -> notFound(id)));
    }

    /** 202 ; {@code ?purge=true} retire aussi les volumes, absent ou {@code false} ils sont gardés. */
    public Mono<ServerResponse> deleteDataStore(ServerRequest request) {
        String id = request.pathVariable("datastore_id");
        String purge = request.queryParam("purge").orElse("false");
        if (!"true".equals(purge) && !"false".equals(purge)) {
            return Mono.error(SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException("purge", "a boolean", purge));
        }
        return this.tenants.getTenant(request)
                .flatMap(tenant -> this.manager.deleteDataStore(tenant, id, "true".equals(purge)))
                .flatMap(d -> ServerResponse.accepted().build())
                .switchIfEmpty(Mono.defer(() -> notFound(id)));
    }

    public Mono<ServerResponse> startDataStore(ServerRequest request) {
        String id = request.pathVariable("datastore_id");
        return this.tenants.getTenant(request)
                .flatMap(tenant -> this.manager.startDataStore(tenant, id))
                .flatMap(d -> ServerResponse.accepted().build())
                .switchIfEmpty(Mono.defer(() -> notFound(id)));
    }

    public Mono<ServerResponse> stopDataStore(ServerRequest request) {
        String id = request.pathVariable("datastore_id");
        return this.tenants.getTenant(request)
                .flatMap(tenant -> this.manager.stopDataStore(tenant, id))
                .flatMap(d -> ServerResponse.accepted().build())
                .switchIfEmpty(Mono.defer(() -> notFound(id)));
    }

    public Mono<ServerResponse> getLogs(ServerRequest request) {
        String id = request.pathVariable("datastore_id");
        return this.tenants.getTenant(request)
                .flatMap(tenant -> this.manager.getLogs(tenant, id, request.queryParam("cursor").orElse(null)))
                .flatMap(logs -> ServerResponse.ok()
                        .header("X-Cursor", logs.getCursor() == null ? "" : logs.getCursor())
                        .contentType(MediaType.APPLICATION_JSON)
                        .bodyValue(logs.getLogs()))
                .switchIfEmpty(Mono.defer(() -> notFound(id)));
    }

    public Mono<ServerResponse> inspectDataStore(ServerRequest request) {
        String id = request.pathVariable("datastore_id");
        return this.tenants.getTenant(request)
                .flatMap(tenant -> this.manager.inspectDataStore(tenant, id))
                .flatMap(DataStoreHandler::ok)
                .switchIfEmpty(Mono.defer(() -> notFound(id)));
    }

    // ── La politique des moteurs ───────────────────────────────────────────────────────────────

    public Mono<ServerResponse> findEngines(ServerRequest request) {
        return this.tenants.getTenant(request)
                .flatMap(tenant -> this.policies.findEngines(tenant).collectList())
                .flatMap(DataStoreHandler::ok);
    }

    public Mono<ServerResponse> setDefaultPolicy(ServerRequest request) {
        return this.policies.setDefault(request.pathVariable("engine"), request.bodyToMono(DataStoreEnginePolicy.class))
                .flatMap(DataStoreHandler::ok);
    }

    public Mono<ServerResponse> setTenantPolicy(ServerRequest request) {
        return this.policies.setForTenant(request.pathVariable("tenant_id"), request.pathVariable("engine"),
                        request.bodyToMono(DataStoreEnginePolicy.class))
                .flatMap(DataStoreHandler::ok);
    }

    public Mono<ServerResponse> deleteTenantPolicy(ServerRequest request) {
        return this.policies.deleteForTenant(request.pathVariable("tenant_id"), request.pathVariable("engine"))
                .then(ServerResponse.noContent().build());
    }
}
