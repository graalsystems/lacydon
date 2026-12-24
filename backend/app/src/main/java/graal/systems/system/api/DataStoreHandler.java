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
 * The non-SQL managed data stores ({@code /datastores}) and the policy of their engines (
 * {@code /datastore-engines}, {@code /tenants/{tenantId}/datastore-engines}), ADR 0120. Permissions are checked by
 * the managers BEFORE the body is read; an unknown or unreadable data store returns 404
 * {@code DATASTORE_NOT_FOUND}.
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

    /** 201; ADR 0108: after the data store is committed, its managed connection in its project. */
    public Mono<ServerResponse> createDataStore(ServerRequest request) {
        return this.tenants.getTenant(request)
                // Permission BEFORE body (review of 2026-11-14): without /datastore/create, 403 — never the 400 of a bad body.
                .flatMap(tenant -> this.manager.requireDataStoreCreate(tenant)
                        .then(Mono.defer(() -> request.bodyToMono(DataStore.class)))
                        .switchIfEmpty(Mono.error(() -> StandardErrorCodes.MISSING_PARAMETER.wrapAsException("engine")))
                        .flatMap(d -> this.manager.createDataStore(tenant, d))
                        .flatMap(d -> this.managedConnections.ensure(tenant, d)))
                .flatMap(d -> ServerResponse.created(request.uriBuilder().pathSegment(d.getId()).build())
                        .contentType(MediaType.APPLICATION_JSON)
                        .bodyValue(d));
    }

    /**
     * JSON Patch; a change of {@code replication.replicas} counts as scaling. Attached, detached: the connection
     * follows.
     */
    public Mono<ServerResponse> updateDataStore(ServerRequest request) {
        String id = request.pathVariable("datastore_id");
        return this.tenants.getTenant(request)
                .flatMap(tenant -> this.manager.findDataStoreById(tenant, id)
                        // /datastore/edit BEFORE the body and applyPatch: a reader gets 403, not the 400 of an invalid patch.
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

    /** 202; {@code ?purge=true} also removes the volumes, absent or {@code false} they are kept. */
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

    // ── The engine policy ───────────────────────────────────────────────────────────────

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
