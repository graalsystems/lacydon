package graal.systems.iam.api;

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
import graal.systems.core.SharedErrorCodes;
import graal.systems.iam.IdentityProvider;
import graal.systems.iam.StandardErrorCodes;
import graal.systems.iam.port.IdentityProviderManagerInputPort;
import graal.systems.iam.port.RoleManagerInputPort;
import graal.systems.rest.JsonUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

import static graal.systems.iam.api.Constants.DATA_ERROR;

@Slf4j
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class IdentityProviderHandler {

    private final IdentityProviderManagerInputPort identityManagerInputPort;
    private final TenantWebArgumentResolver tenantWebArgumentResolver;
    private final RoleManagerInputPort roleManagerInputPort;
    private final ObjectMapper objectMapper;

    public Mono<ServerResponse> findIdentityProviders(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.identityManagerInputPort.findIdentityProviders(tenant)
                                .collectList()
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(Constants.DATA_IDENTITY_PROVIDER)
                                        .bodyValue(m)));
    }

    public Mono<ServerResponse> findIdentityProviderById(ServerRequest request) {
        String identity = request.pathVariable("identity_provider_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.identityManagerInputPort.findIdentityProviderById(tenant, identity)
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(Constants.DATA_IDENTITY_PROVIDER)
                                        .bodyValue(m))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.IDENTITY_NOT_FOUND.getError(identity))
                                ));
    }

    public Mono<ServerResponse> createIdentityProvider(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        request.bodyToMono(IdentityProvider.class)
                                .flatMap(identity -> this.identityManagerInputPort.createIdentityProvider(tenant, identity))
                                .flatMap(m -> ServerResponse.created(request.uriBuilder().pathSegment(m.getId()).build())
                                        .contentType(Constants.DATA_IDENTITY_PROVIDER)
                                        .bodyValue(m)))
                ;
    }

    public Mono<ServerResponse> deleteIdentityProviderById(ServerRequest request) {
        String identityId = request.pathVariable("identity_provider_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.identityManagerInputPort.deleteIdentityProviderById(tenant, identityId)
                                .flatMap(m -> ServerResponse.accepted().build())
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.IDENTITY_PROVIDER_NOT_FOUND.getError(identityId))
                                ));
    }

    private IdentityProvider applyPatchToIdentityProvider(JsonPatch patch, IdentityProvider targetIdentityProvider) {
        return JsonUtils.applyPatch(this.objectMapper, patch, targetIdentityProvider, IdentityProvider.class);
    }

    public Mono<ServerResponse> updateIdentityProvider(ServerRequest request) {
        String identityId = request.pathVariable("identity_provider_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.identityManagerInputPort.findIdentityProviderById(tenant, identityId)
                                .flatMap(identity ->
                                        request.bodyToMono(JsonNode.class)
                                                .flatMap(body -> {
                                                    // `client_secret` est en écriture seule : `replace /client_secret`
                                                    // échouait en « no such path », et le report du nouveau secret vers
                                                    // Keycloak n'était atteignable par AUCUN PATCH (2026-10-05, graal-20
                                                    // sur k3d). Séparé du patch, posé après ; le retirer : 400 nommé.
                                                    JsonUtils.WriteOnlyPatch split = JsonUtils.splitWriteOnly(body, "client_secret");
                                                    if (split.removed()) {
                                                        return Mono.error(StandardErrorCodes.IDENTITY_PROVIDER_INVALID.wrapAsException("its client_secret can be replaced, not removed"));
                                                    }
                                                    var patched = applyPatchToIdentityProvider(JsonUtils.toJsonPatch(split.others()), identity);
                                                    split.value().ifPresent(patched::setClientSecret);
                                                    return this.identityManagerInputPort.updateIdentityProvider(tenant, identity, patched);
                                                })
                                                .flatMap(e -> ServerResponse.ok()
                                                        .contentType(Constants.DATA_IDENTITY_PROVIDER)
                                                        .bodyValue(e)))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.IDENTITY_PROVIDER_NOT_FOUND.getError(identityId))
                                ));
    }
}
