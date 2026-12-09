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

    // ┌─ /api/v1/tenants EST L'API DE LA PLATEFORME (2026-10-03, signalé par graal-20) ───────────────┐
    // │ Avant : AUCUN contrôle au-delà de « authentifié », et le locataire visé venait du CHEMIN : un   │
    // │ utilisateur ordinaire de A listait tous les locataires, supprimait B (realm compris), ou        │
    // │ PATCHait ses métadonnées — l'endpoint S3 vers un stockage à lui. Désormais, ici et non dans     │
    // │ TenantManager (la chaîne de sécurité et les ponts y lisent) :                                   │
    // │  - lister, créer, modifier, supprimer : RbacService.isPlatformAdministrator() seul ;            │
    // │  - lire un locataire : le sien (X-Tenant du jeton), secrets caviardés ; un autre → 404 ;        │
    // │  - le lookup public ?attribute=realm reste ouvert (route à part, findRealmByTenantId).         │
    // └──────────────────────────────────────────────────────────────────────────────────────────────────┘

    private Mono<Void> platformOnly(String what) {
        return this.rbacService.isPlatformAdministrator()
                .flatMap(admin -> admin ? Mono.<Void>empty()
                        : Mono.error(graal.systems.core.SharedErrorCodes.UNAUTHORIZED.wrapAsException(what)));
    }

    /** {@code true} : l'appelant est administrateur de la plateforme, ou c'est SON locataire. */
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
     * {@code POST /tenants/{id}/storage} (2026-10-03) : reprovisionne le stockage objet d'un locataire
     * existant. Plateforme seule ; synchrone, donc 200 avec le locataire caviarde.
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
     * La réponse du lookup PUBLIC {@code ?attribute=realm} (page de connexion, avant toute session).
     *
     * <p>Un {@code Map.of(...)} jusqu'au 2026-11-04 : il lève sur une valeur nulle — un locataire sans
     * description ({@code s_tenant.tenant.description} est nullable) rendait 500 sur sa page de connexion —
     * et son ordre d'itération change d'une JVM à l'autre. Désormais l'ordre du schéma {@code Tenant} du
     * contrat, et une absence n'est pas écrite (NON_EMPTY, ADR 0014). Preuve :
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
