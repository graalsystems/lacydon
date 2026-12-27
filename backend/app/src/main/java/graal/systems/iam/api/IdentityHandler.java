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
import graal.systems.core.*;
import graal.systems.iam.StandardErrorCodes;
import graal.systems.iam.port.IdentityManagerInputPort;
import graal.systems.iam.port.RoleManagerInputPort;
import graal.systems.rest.JsonUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.codec.JacksonCodecSupport;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

import static graal.systems.iam.api.Constants.DATA_ERROR;

@Slf4j
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class IdentityHandler {

    private final graal.systems.security.rbac.RbacService rbacService;

    private final IdentityManagerInputPort identityManagerInputPort;
    private final TenantWebArgumentResolver tenantWebArgumentResolver;
    private final RoleManagerInputPort roleManagerInputPort;
    private final ObjectMapper objectMapper;

    /**
     * The PLATFORM administrator (2026-10-03). Before: any token whose {@code iss} ends with
     * {@code realms/admin} — including an Application or a job identity of the {@code graal-admin}
     * tenant, without the {@code platform-admin} role. Guard: {@code PlatformAdministratorOnlyTest}.
     */
    private Mono<Boolean> isAdmin() {
        return this.rbacService.isPlatformAdministrator();
    }

    //    public Mono<ServerResponse> findInfrastructures(ServerRequest request) {
//        return isAdmin()
//                .flatMap(isAdmin -> this.tenantWebArgumentResolver.getTenant(request)
//                        .flatMap(tenant ->
//                                this.infrastructureManagerInputPort.findInfrastructures(tenant)
//                                        .collectList()
//                                        .flatMap(m -> ServerResponse.ok()
//                                                .contentType(SharedRestConstants.DATA_INFRASTRUCTURE)
//                                                .hint(JacksonCodecSupport.JSON_VIEW_HINT, isAdmin ? Views.Internal.class : Views.Public.class)
//                                                .bodyValue(m))));
//    }
    public Mono<ServerResponse> findIdentityByName(ServerRequest request) {
        String identity = request.queryParam("name").orElseThrow(() -> SharedErrorCodes.MISSING_PARAMETER.wrapAsException("name"));
        return isAdmin()
                .flatMap(isAdmin -> this.tenantWebArgumentResolver.getTenant(request)
                        .flatMap(tenant ->
                                this.identityManagerInputPort.findIdentityByName(tenant, identity)
                                        .flatMap(m -> ServerResponse.ok()
                                                .contentType(Constants.DATA_IDENTITY)
                                                .hint(JacksonCodecSupport.JSON_VIEW_HINT, isAdmin ? Views.Internal.class : Views.Public.class)
                                                .bodyValue(m))
                                        .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                .contentType(Constants.DATA_ERROR)
                                                .bodyValue(StandardErrorCodes.IDENTITY_NOT_FOUND.getError(identity))
                                        )));
    }

    public Mono<ServerResponse> findIdentities(ServerRequest request) {
        return isAdmin()
                .flatMap(isAdmin -> this.tenantWebArgumentResolver.getTenant(request)
                        .flatMap(tenant ->
                                this.identityManagerInputPort.findIdentities(tenant)
                                        .collectList()
                                        .flatMap(m -> ServerResponse.ok()
                                                .contentType(Constants.DATA_IDENTITY)
                                                .hint(JacksonCodecSupport.JSON_VIEW_HINT, isAdmin ? Views.Internal.class : Views.Public.class)
                                                .bodyValue(m))));
    }

    public Mono<ServerResponse> findIdentityById(ServerRequest request) {
        String identity = request.pathVariable("identity_id");
        return isAdmin()
                .flatMap(isAdmin -> this.tenantWebArgumentResolver.getTenant(request)
                        .flatMap(tenant ->
                                this.identityManagerInputPort.findIdentityById(tenant, identity)
                                        .flatMap(m -> ServerResponse.ok()
                                                .contentType(Constants.DATA_IDENTITY)
                                                .hint(JacksonCodecSupport.JSON_VIEW_HINT, isAdmin ? Views.Internal.class : Views.Public.class)
                                                .bodyValue(m))
                                        .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                .contentType(Constants.DATA_ERROR)
                                                .bodyValue(StandardErrorCodes.IDENTITY_NOT_FOUND.getError(identity))
                                        )));
    }

    public Mono<ServerResponse> createIdentity(ServerRequest request) {
        return isAdmin()
                .flatMap(isAdmin -> this.tenantWebArgumentResolver.getTenant(request)
                        .flatMap(tenant ->
                                request.bodyToMono(Identity.class)
                                        .flatMap(identity -> this.identityManagerInputPort.createIdentity(tenant, identity))
                                        // Internal view for EVERY caller: this is the one-time reveal of the secret
                                        // (IdentityMixin). Reads, for their part, keep isAdmin ? Internal : Public.
                                        .flatMap(m -> ServerResponse.created(request.uriBuilder().pathSegment(m.getId()).build())
                                                .contentType(Constants.DATA_IDENTITY)
                                                .hint(JacksonCodecSupport.JSON_VIEW_HINT, Views.Internal.class)
                                                .bodyValue(m))))
                ;
    }

    public Mono<ServerResponse> deleteIdentityById(ServerRequest request) {
        String identityId = request.pathVariable("identity_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.identityManagerInputPort.deleteIdentityById(tenant, identityId)
                                .flatMap(m -> ServerResponse.accepted().build())
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.IDENTITY_NOT_FOUND.getError(identityId))
                                ));
    }

    /**
     * {@code POST /identities/{identity_id}/secret} ({@code rotateIdentitySecret}): Internal view
     * for EVERY caller, as at creation — this is the one-time reveal of the new secret.
     */
    public Mono<ServerResponse> rotateIdentitySecret(ServerRequest request) {
        String identityId = request.pathVariable("identity_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.identityManagerInputPort.rotateIdentitySecret(tenant, identityId)
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(Constants.DATA_IDENTITY)
                                        .hint(JacksonCodecSupport.JSON_VIEW_HINT, Views.Internal.class)
                                        .bodyValue(m))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.IDENTITY_NOT_FOUND.getError(identityId))
                                ));
    }

    public Mono<ServerResponse> findRolesForIdentity(ServerRequest request) {
        String identityId = request.pathVariable("identity_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.identityManagerInputPort.findIdentityById(tenant, identityId)
                                .flatMap(i -> this.roleManagerInputPort.findRolesAssignedForIdentity(tenant, i)
                                        .collectList()
                                        .flatMap(m -> ServerResponse.ok()
                                                .contentType(Constants.DATA_ROLE_AND_ASSIGNMENT)
                                                .bodyValue(m)))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.IDENTITY_NOT_FOUND.getError(identityId)))
                );
    }

    private Identity applyPatchToIdentity(JsonPatch patch, Identity targetIdentity) {
        return JsonUtils.applyPatch(this.objectMapper, patch, targetIdentity, Identity.class);
    }

    public Mono<ServerResponse> updateIdentity(ServerRequest request) {
        String identityId = request.pathVariable("identity_id");
        // The view used for reads (audit of 2026-10-25): without it, the PATCH response returned the UNSEALED secret
        // (IdentityManager.updateIdentity returns the opened identity) to any editor of the identity.
        return isAdmin()
                .flatMap(isAdmin -> this.tenantWebArgumentResolver.getTenant(request)
                        .flatMap(tenant ->
                                this.identityManagerInputPort.findIdentityById(tenant, identityId)
                                        .flatMap(identity ->
                                                request.bodyToMono(JsonNode.class)
                                                        .map(JsonUtils::toJsonPatch)
                                                        .flatMap(p ->
                                                                this.identityManagerInputPort.updateIdentity(tenant, identity, applyPatchToIdentity(p, identity))
                                                                        .flatMap(e -> ServerResponse.ok()
                                                                                .contentType(Constants.DATA_IDENTITY)
                                                                                .hint(JacksonCodecSupport.JSON_VIEW_HINT, isAdmin ? Views.Internal.class : Views.Public.class)
                                                                                .bodyValue(e))))
                                        .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                .contentType(DATA_ERROR)
                                                .bodyValue(StandardErrorCodes.IDENTITY_NOT_FOUND.getError(identityId))
                                        )));
    }
}
