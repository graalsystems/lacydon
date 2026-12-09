package graal.systems.system.api;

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
import graal.systems.system.Infrastructure;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.adapter.JobSchedulerAdapter;
import graal.systems.system.api.common.TenantWebArgumentResolver;
import graal.systems.system.port.InfrastructureManagerInputPort;
import graal.systems.core.InternalAuthentication;
import graal.systems.core.Views;
import graal.systems.core.date.InstantFactory;
import graal.systems.network.PublicIpServiceManager;
import graal.systems.rest.JsonUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.MediaType;
import org.springframework.http.codec.JacksonCodecSupport;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

import java.util.stream.Collectors;

import static graal.systems.system.api.Constants.*;

@Slf4j
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class InfrastructureHandler {

    private final InfrastructureManagerInputPort infrastructureManagerInputPort;
    private final TenantWebArgumentResolver tenantWebArgumentResolver;
    private final InstantFactory instantFactory;
    private final ObjectMapper objectMapper;
    private final PublicIpServiceManager publicIpServiceManager;
    private final JobSchedulerAdapter jobSchedulerAdapter;
    private final graal.systems.security.rbac.RbacService rbacService;

    /**
     * Choisit la vue Internal (cible et kubeconfig compris) : l'administrateur de la PLATEFORME seul
     * (2026-10-03). Avant, tout jeton du realm {@code admin} — une Application, un client sans
     * {@code platform-admin} — recevait la vue Internal.
     */
    private Mono<Boolean> isAdmin() {
        return this.rbacService.isPlatformAdministrator();
    }

    public Mono<ServerResponse> findInfrastructures(ServerRequest request) {
        return isAdmin()
                .flatMap(isAdmin -> this.tenantWebArgumentResolver.getTenant(request)
                        .flatMap(tenant ->
                                this.infrastructureManagerInputPort.findInfrastructures(tenant)
                                        .collectList()
                                        .flatMap(m -> ServerResponse.ok()
                                                .contentType(Constants.DATA_INFRASTRUCTURE)
                                                .hint(JacksonCodecSupport.JSON_VIEW_HINT, isAdmin ? Views.Internal.class : Views.Public.class)
                                                .bodyValue(InfrastructureResponses.redacted(m)))));
    }

    public Mono<ServerResponse> findInfrastructureById(ServerRequest request) {
        String infrastructure = request.pathVariable("infrastructure_id");
        return isAdmin()
                .flatMap(isAdmin -> this.tenantWebArgumentResolver.getTenant(request)
                        .flatMap(tenant ->
                                this.infrastructureManagerInputPort.findInfrastructureById(tenant, infrastructure)
                                        .flatMap(m -> ServerResponse.ok()
                                                .contentType(Constants.DATA_INFRASTRUCTURE)
                                                .hint(JacksonCodecSupport.JSON_VIEW_HINT, isAdmin ? Views.Internal.class : Views.Public.class)
                                                .bodyValue(InfrastructureResponses.redacted(m)))
                                        .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                .contentType(Constants.DATA_ERROR)
                                                .bodyValue(StandardErrorCodes.INFRASTRUCTURE_NOT_FOUND.getError(infrastructure))
                                        )));
    }


    public Mono<ServerResponse> deleteInfrastructureById(ServerRequest request) {
        String infrastructure = request.pathVariable("infrastructure_id");
        return isAdmin()
                .flatMap(isAdmin -> this.tenantWebArgumentResolver.getTenant(request)
                        .flatMap(tenant ->
                                this.infrastructureManagerInputPort.deleteInfrastructureById(tenant, infrastructure)
                                        .flatMap(m -> ServerResponse.accepted().build())
                                        .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                .contentType(Constants.DATA_ERROR)
                                                .bodyValue(StandardErrorCodes.INFRASTRUCTURE_NOT_FOUND.getError(infrastructure))
                                        )));
    }

    public Mono<ServerResponse> createInfrastructure(ServerRequest request) {
        String privateTenantId = request.queryParam("private_tenant_id").map(String::trim).filter(v -> !v.isEmpty()).orElse(null);
        return isAdmin()
                .flatMap(isAdmin -> {
                    // Right BEFORE any body parsing or validation (RightBeforeValidationTest).
                    if (privateTenantId != null && !isAdmin) {
                        return Mono.error(new ResponseStatusException(HttpStatus.FORBIDDEN, "PRIVATE_TENANT_PLATFORM_ADMIN_ONLY: only the platform administrator can create an infrastructure private to a tenant"));
                    }
                    return Mono.just(isAdmin);
                })
                .flatMap(isAdmin -> this.tenantWebArgumentResolver.getTenant(request)
                        .flatMap(tenant ->
                                request.bodyToMono(Infrastructure.class)
                                        .flatMap(infrastructure -> privateTenantId == null
                                                ? this.infrastructureManagerInputPort.createInfrastructure(tenant, infrastructure, skipCheck(request))
                                                : this.tenantWebArgumentResolver.getTenantById(privateTenantId)
                                                        .flatMap(owner -> this.infrastructureManagerInputPort.createPrivateInfrastructure(tenant, owner, infrastructure, skipCheck(request))))
                                        .flatMap(m -> ServerResponse.created(request.uriBuilder().pathSegment(m.getId()).build())
                                                .contentType(DATA_INFRASTRUCTURE)
                                                .bodyValue(InfrastructureResponses.redacted(m)))))
                ;
    }

    public Mono<ServerResponse> findCapacityByInfrastructureById(ServerRequest request) {
        String infrastructure = request.pathVariable("infrastructure_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.infrastructureManagerInputPort.findCapacityByInfrastructureById(tenant, infrastructure)
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(Constants.DATA_CAPACITY)
                                        .bodyValue(m))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.INFRASTRUCTURE_NOT_FOUND.getError(infrastructure))
                                ));
    }

    /** Le kubeconfig n'est jamais lu par le patch (KubeconfigPatchGuard, vérification finale du 2026-10-24). */
    private Infrastructure applyPatchToInfrastructure(JsonPatch patch, Infrastructure targetInfrastructure) {
        return KubeconfigPatchGuard.apply(this.objectMapper, patch, targetInfrastructure);
    }

    public Mono<ServerResponse> updateInfrastructure(ServerRequest request) {
        String infrastructureId = request.pathVariable("infrastructure_id");
        return isAdmin()
                .flatMap(isAdmin -> this.tenantWebArgumentResolver.getTenant(request)
                        .flatMap(tenant ->
                                this.infrastructureManagerInputPort.findInfrastructureById(tenant, infrastructureId)
                                        .flatMap(infrastructure ->
                                                request.bodyToMono(JsonNode.class)
                                                        .map(KubeconfigPatchGuard::check)
                                                        .map(JsonUtils::toJsonPatch)
                                                        .flatMap(p ->
                                                                this.infrastructureManagerInputPort.updateInfrastructure(tenant, infrastructure,
                                                                                InfrastructureResponses.keepMaskedSecrets(infrastructure, applyPatchToInfrastructure(p, infrastructure)), skipCheck(request))
                                                                        .flatMap(e -> ServerResponse.ok()
                                                                                .contentType(DATA_INFRASTRUCTURE)
                                                                                .hint(JacksonCodecSupport.JSON_VIEW_HINT, isAdmin ? Views.Internal.class : Views.Public.class)
                                                                                .bodyValue(InfrastructureResponses.redacted(e)))))
                                        .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                .contentType(DATA_ERROR)
                                                .bodyValue(StandardErrorCodes.INFRASTRUCTURE_NOT_FOUND.getError(infrastructureId))
                                        )));
    }

    /** {@code ?skip_check=true} : écrire sans vérifier les droits du kubeconfig — administrateur de la plateforme seul (2026-10-23). */
    static boolean skipCheck(ServerRequest request) {
        return request.queryParam("skip_check").map(v -> "true".equalsIgnoreCase(v.trim())).orElse(false);
    }

    /**
     * {@code POST /infrastructures/{infrastructureId}/check} (2026-10-23) : les droits du kubeconfig dans
     * le namespace d'exécution de l'infrastructure, en JSON. Réservé à qui peut la modifier ; aucun corps.
     */
    public Mono<ServerResponse> checkInfrastructure(ServerRequest request) {
        String infrastructureId = request.pathVariable("infrastructure_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.infrastructureManagerInputPort.checkInfrastructure(tenant, infrastructureId)
                        .flatMap(check -> ServerResponse.ok()
                                .contentType(MediaType.APPLICATION_JSON)
                                .bodyValue(check))
                        .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                .contentType(DATA_ERROR)
                                .bodyValue(StandardErrorCodes.INFRASTRUCTURE_NOT_FOUND.getError(infrastructureId))));
    }

    public Mono<ServerResponse> findPublicIpsByInfrastructureId(ServerRequest request) {
        String infrastructureId = request.pathVariable("infrastructure_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.infrastructureManagerInputPort.findInfrastructureById(tenant, infrastructureId)
                                .flatMap(infrastructure -> this.publicIpServiceManager.findAnyPublicIpsForServiceAndRegion(infrastructure.getType(), infrastructure.getLocation())
                                        .map(i -> i.stream().map(e -> e.getPrefix()).collect(Collectors.toList()))
                                        .flatMap(m -> ServerResponse.ok()
                                                .contentType(MediaType.APPLICATION_JSON)
                                                .bodyValue(m)))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.INFRASTRUCTURE_NOT_FOUND.getError(infrastructureId))
                                ));
    }

    public Mono<ServerResponse> findServicesByInfrastructureId(ServerRequest request) {
        String infrastructureId = request.pathVariable("infrastructure_id");
        return isAdmin()
                .flatMap(isAdmin -> this.tenantWebArgumentResolver.getTenant(request)
                        .flatMap(tenant ->
                                this.infrastructureManagerInputPort.findInfrastructureById(tenant, infrastructureId)
                                        .flatMap(infrastructure ->
                                                this.jobSchedulerAdapter.findServicesByInfrastructure(infrastructure)
                                                        .flatMap(m -> ServerResponse.ok()
                                                                .contentType(DATA_SERVICES)
                                                                .bodyValue(m)))
                                        .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                .contentType(DATA_ERROR)
                                                .bodyValue(StandardErrorCodes.INFRASTRUCTURE_NOT_FOUND.getError(infrastructureId))
                                        )));
    }
}
