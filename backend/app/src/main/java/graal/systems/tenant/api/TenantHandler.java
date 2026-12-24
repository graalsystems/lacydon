package graal.systems.tenant.api;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.github.fge.jsonpatch.JsonPatch;
import graal.systems.core.Tenant;
import graal.systems.core.Views;
import graal.systems.rest.JsonUtils;
import graal.systems.tenant.StandardErrorCodes;
import graal.systems.tenant.port.TenantManagerInputPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.codec.JacksonCodecSupport;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.Map;

import static graal.systems.tenant.api.Constants.DATA_ERROR;

@Slf4j
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class TenantHandler {

    private final TenantManagerInputPort tenantManagerInputPort;
    private final ObjectMapper objectMapper;
    private final graal.systems.security.rbac.RbacService rbacService;

    // ┌─ /api/v1/tenants IS THE PLATFORM API (2026-10-03, reported by graal-20) ──────────────────────┐
    // │ Before: NO check beyond "authenticated", and the targeted tenant came from the PATH: an       │
    // │ ordinary user of A listed all tenants, deleted B (realm included), or                         │
    // │ PATCHed its metadata — the S3 endpoint to a storage of their own. Now, here and not in        │
    // │ TenantManager (the security chain and the bridges read there):                                │
    // │  - list, create, modify, delete: RbacService.isPlatformAdministrator() only;                  │
    // │  - read a tenant: one's own (the token's X-Tenant), secrets redacted; another one → 404;      │
    // │  - the public lookup ?attribute=realm stays open (separate route, findRealmByTenantId).       │
    // └───────────────────────────────────────────────────────────────────────────────────────────────┘

    private Mono<Void> platformOnly(String what) {
        return this.rbacService.isPlatformAdministrator()
                .flatMap(admin -> admin ? Mono.<Void>empty()
                        : Mono.error(graal.systems.core.SharedErrorCodes.UNAUTHORIZED.wrapAsException(what)));
    }

    /** {@code true}: the caller is a platform administrator, or it is THEIR tenant. */
    private Mono<Boolean> canRead(String tenantId) {
        return this.rbacService.isPlatformAdministrator()
                .flatMap(admin -> admin ? Mono.just(true)
                        : org.springframework.security.core.context.ReactiveSecurityContextHolder.getContext()
                        .map(c -> c.getAuthentication())
                        .filter(graal.systems.core.InternalAuthentication.class::isInstance)
                        .map(a -> tenantId.equals(((graal.systems.core.InternalAuthentication) a).getTenantId()))
                        .defaultIfEmpty(false));
    }

    private Mono<ServerResponse> notFound(String tenantId) {
        return ServerResponse.status(HttpStatus.NOT_FOUND)
                .contentType(Constants.DATA_ERROR)
                .bodyValue(StandardErrorCodes.TENANT_NOT_FOUND.getError(tenantId));
    }

    public Mono<ServerResponse> findTenantByTenantId(ServerRequest request) {
        String tenantId = request.pathVariable("tenant_id");
        return canRead(tenantId).flatMap(allowed -> !allowed ? notFound(tenantId) : this.tenantManagerInputPort.findTenantByTenantId(tenantId)
                .flatMap(m -> ServerResponse.ok()
                        .contentType(Constants.DATA_TENANT)
                        .hint(JacksonCodecSupport.JSON_VIEW_HINT, Views.Internal.class)
                        .bodyValue(TenantResponses.redacted(m)))
                .switchIfEmpty(Mono.defer(() -> notFound(tenantId))));
    }

    public Mono<ServerResponse> create(ServerRequest request) {
        return platformOnly("/tenant/create")
                .then(request.bodyToMono(Tenant.class))
                .flatMap(tenant -> this.tenantManagerInputPort.createTenant(tenant))
                .flatMap(m -> ServerResponse.created(request.uriBuilder().pathSegment(m.getId()).build())
                        .contentType(Constants.DATA_TENANT)
                        .hint(JacksonCodecSupport.JSON_VIEW_HINT, Views.Internal.class)
                        .bodyValue(TenantResponses.redacted(m)));
    }

    public Mono<ServerResponse> findTenants(ServerRequest request) {
        return platformOnly("/tenant/read").thenMany(
                Flux.defer(() -> this.tenantManagerInputPort.findTenants()))
                        .collectList()
                        .flatMap(m -> ServerResponse.ok()
                                .contentType(Constants.DATA_TENANT)
                                .hint(JacksonCodecSupport.JSON_VIEW_HINT, Views.Internal.class)
                                .bodyValue(m.stream().map(TenantResponses::redacted).toList()));
    }

    public Mono<ServerResponse> deleteTenantByTenantId(ServerRequest request) {
        String tenantId = request.pathVariable("tenant_id");
        return platformOnly("/tenant/delete")
                .then(Mono.defer(() -> this.tenantManagerInputPort.deleteTenantByTenantId(tenantId)))
                        .flatMap(m -> ServerResponse.accepted().build())
                        .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                .contentType(Constants.DATA_ERROR)
                                .bodyValue(StandardErrorCodes.TENANT_NOT_FOUND.getError(tenantId))
                        );
    }

    private Tenant applyPatchToTenant(JsonPatch patch, Tenant targetTenant) {
        return JsonUtils.applyPatch(this.objectMapper, patch, targetTenant, Tenant.class);
    }


    /**
     * {@code POST /tenants/{id}/storage} (2026-10-03): reprovisions the object storage of an existing
     * tenant. Platform only; synchronous, so 200 with the redacted tenant.
     */
    public Mono<ServerResponse> reprovisionStorage(ServerRequest request) {
        String tenantId = request.pathVariable("tenant_id");
        return platformOnly("/tenant/edit")
                .then(Mono.defer(() -> this.tenantManagerInputPort.reprovisionStorage(tenantId)))
                .flatMap(m -> ServerResponse.ok()
                        .contentType(Constants.DATA_TENANT)
                        .hint(JacksonCodecSupport.JSON_VIEW_HINT, Views.Internal.class)
                        .bodyValue(TenantResponses.redacted(m)))
                .switchIfEmpty(Mono.defer(() -> notFound(tenantId)));
    }

    public Mono<ServerResponse> updateTenant(ServerRequest request) {
        String tenantId = request.pathVariable("tenant_id");
        return platformOnly("/tenant/edit")
                .then(Mono.defer(() -> this.tenantManagerInputPort.findTenantByTenantId(tenantId)))
                        .flatMap(tenant ->
                                request.bodyToMono(JsonNode.class)
                                        .map(JsonUtils::toJsonPatch)
                                        .flatMap(p ->
                                                this.tenantManagerInputPort.updateTenant(tenant, applyPatchToTenant(p, tenant))
                                                        .flatMap(e -> ServerResponse.ok()
                                                                .contentType(Constants.DATA_TENANT)
                                                                .hint(JacksonCodecSupport.JSON_VIEW_HINT, Views.Internal.class)
                                                                .bodyValue(TenantResponses.redacted(e)))))
                        .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                .contentType(DATA_ERROR)
                                .bodyValue(StandardErrorCodes.TENANT_NOT_FOUND.getError(tenantId))
                        );
    }

    /**
     * The response of the PUBLIC lookup {@code ?attribute=realm} (login page, before any session).
     *
     * <p>A {@code Map.of(...)} until 2026-11-04: it throws on a null value — a tenant without a
     * description ({@code s_tenant.tenant.description} is nullable) returned 500 on its login page —
     * and its iteration order changes from one JVM to another. Now the order of the contract's {@code Tenant}
     * schema, and an absence is not written (NON_EMPTY, ADR 0014). Proof:
     * {@code PublicTenantLookupContextTest}.</p>
     */
    static Map<String, String> realmLookup(Tenant tenant) {
        Map<String, String> body = new java.util.LinkedHashMap<>();
        putIfPresent(body, "id", tenant.getId());
        putIfPresent(body, "name", tenant.getName());
        putIfPresent(body, "realm", tenant.getRealm());
        putIfPresent(body, "description", tenant.getDescription());
        return body;
    }

    private static void putIfPresent(Map<String, String> body, String key, String value) {
        if (value != null && !value.isEmpty()) {
            body.put(key, value);
        }
    }

    public Mono<ServerResponse> findRealmByTenantId(ServerRequest request) {
        String tenantId = request.pathVariable("tenant_id");
        return this.tenantManagerInputPort.findTenantByTenantId(tenantId)
                .flatMap(m -> ServerResponse.ok()
                        .contentType(Constants.DATA_TENANT)
                        .bodyValue(realmLookup(m))
                )
                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                        .contentType(Constants.DATA_ERROR)
                        .bodyValue(StandardErrorCodes.TENANT_NOT_FOUND.getError(tenantId))
                );
    }
}
