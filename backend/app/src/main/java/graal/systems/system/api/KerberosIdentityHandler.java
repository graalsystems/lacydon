package graal.systems.system.api;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.github.fge.jsonpatch.JsonPatch;
import graal.systems.core.Tenant;
import graal.systems.rest.JsonUtils;
import graal.systems.system.KerberosIdentity;
import graal.systems.system.KerberosRealm;
import graal.systems.system.Project;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.api.common.TenantWebArgumentResolver;
import graal.systems.system.port.KerberosIdentityManagerInputPort;
import graal.systems.system.port.ProjectManagerInputPort;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;

import static graal.systems.system.api.Constants.DATA_ERROR;
import static graal.systems.system.api.Constants.DATA_KERBEROS_IDENTITY;
import static graal.systems.system.api.Constants.DATA_KERBEROS_REALM;

/**
 * Les realms Kerberos du locataire ({@code /kerberos/realms}) et les identités Kerberos d'un projet
 * ({@code /projects/{projectId}/kerberos-identities}) : ADR 0114, points 3 et 4, lot K2 (PR des ressources, 2026-11-25).
 *
 * <p>Le corps est passé NON LU au domaine ({@link KerberosIdentityManagerInputPort}), qui vérifie le droit avant de le lire ;
 * un PATCH (JSON Patch, RFC 6902) s'applique à la VUE courante, celle d'un {@code GET}. Les vues sont écrites ici, champ par
 * champ, sans valeur vide (NON_EMPTY) : jamais une valeur de secret, jamais une clé.</p>
 */
@Component
public class KerberosIdentityHandler {

    private static final ParameterizedTypeReference<Map<String, Object>> BODY = new ParameterizedTypeReference<>() {
    };
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static final Class<Map<String, Object>> MAP = (Class) Map.class;

    private final KerberosIdentityManagerInputPort manager;
    private final ProjectManagerInputPort projects;
    private final TenantWebArgumentResolver tenants;
    private final ObjectMapper objectMapper;

    public KerberosIdentityHandler(KerberosIdentityManagerInputPort manager, ProjectManagerInputPort projects,
                                   TenantWebArgumentResolver tenants, ObjectMapper objectMapper) {
        this.manager = manager;
        this.projects = projects;
        this.tenants = tenants;
        this.objectMapper = objectMapper;
    }

    // --- vues ----------------------------------------------------------------------------------------------------------

    static Map<String, Object> view(KerberosRealm realm) {
        Map<String, Object> view = new LinkedHashMap<>();
        put(view, "id", realm.getId());
        put(view, "name", realm.getName());
        put(view, "kdcs", realm.getKdcs());
        put(view, "enctypes", realm.getEnctypes());
        put(view, "domain_realm", realm.getDomainRealm());
        put(view, "capaths", realm.getCapaths());
        put(view, "ticket_lifetime", realm.getTicketLifetime());
        put(view, "renew_lifetime", realm.getRenewLifetime());
        put(view, "description", realm.getDescription());
        if (realm.isManaged()) {
            view.put("managed", true);
        }
        put(view, "owner", realm.getOwner());
        put(view, "created", realm.getCreated() == null ? null : realm.getCreated().toString());
        put(view, "updated", realm.getUpdated() == null ? null : realm.getUpdated().toString());
        return view;
    }

    static Map<String, Object> view(KerberosIdentity identity) {
        Map<String, Object> view = new LinkedHashMap<>();
        put(view, "id", identity.getId());
        put(view, "project_id", identity.getProjectId());
        put(view, "name", identity.getName());
        put(view, "principal", identity.getPrincipal());
        put(view, "realm_id", identity.getRealmId());
        put(view, "source", identity.getSource());
        put(view, "secret_id", identity.getSecretId());
        put(view, "infrastructure_id", identity.getInfrastructureId());
        put(view, "secret_name", identity.getSecretName());
        put(view, "secret_key", identity.getSecretKey());
        put(view, "content", identity.getContent());
        put(view, "kvno", identity.getKvno());
        put(view, "enctypes_observed", identity.getEnctypesObserved());
        put(view, "kvno_observed_at", identity.getKvnoObservedAt() == null ? null : identity.getKvnoObservedAt().toString());
        put(view, "expires_at", identity.getExpiresAt() == null ? null : identity.getExpiresAt().toString());
        put(view, "owner", identity.getOwner());
        put(view, "created", identity.getCreated() == null ? null : identity.getCreated().toString());
        put(view, "updated", identity.getUpdated() == null ? null : identity.getUpdated().toString());
        return view;
    }

    private static void put(Map<String, Object> view, String key, Object value) {
        if (value == null || value instanceof List<?> l && l.isEmpty() || value instanceof Map<?, ?> m && m.isEmpty()) {
            return;
        }
        view.put(key, value);
    }

    private static Mono<ServerResponse> notFound(StandardErrorCodes code, Object... args) {
        return ServerResponse.status(HttpStatus.NOT_FOUND).contentType(DATA_ERROR).bodyValue(code.getError(args));
    }

    /** Le PATCH : le document JSON Patch du corps, appliqué à la vue courante (lu APRÈS le droit, par le domaine). */
    private Mono<Map<String, Object>> patched(ServerRequest request, Map<String, Object> current) {
        return request.bodyToMono(JsonNode.class)
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.MISSING_PARAMETER.wrapAsException("body")))
                .map(JsonUtils::toJsonPatch)
                .map((JsonPatch patch) -> JsonUtils.applyPatch(this.objectMapper, patch, current, MAP));
    }

    // --- /kerberos/realms -------------------------------------------------------------------------------------------

    public Mono<ServerResponse> findRealms(ServerRequest request) {
        return this.tenants.getTenant(request)
                .flatMap(tenant -> this.manager.findRealms(tenant).map(KerberosIdentityHandler::view).collectList())
                .flatMap(list -> ServerResponse.ok().contentType(DATA_KERBEROS_REALM).bodyValue(list));
    }

    public Mono<ServerResponse> createRealm(ServerRequest request) {
        return this.tenants.getTenant(request)
                .flatMap(tenant -> this.manager.createRealm(tenant, request.bodyToMono(BODY)))
                .flatMap(realm -> ServerResponse.created(request.uriBuilder().pathSegment(realm.getId()).build())
                        .contentType(DATA_KERBEROS_REALM).bodyValue(view(realm)));
    }

    public Mono<ServerResponse> findRealmById(ServerRequest request) {
        String id = request.pathVariable("realm_id");
        return this.tenants.getTenant(request)
                .flatMap(tenant -> this.manager.findRealm(tenant, id))
                .flatMap(realm -> ServerResponse.ok().contentType(DATA_KERBEROS_REALM).bodyValue(view(realm)))
                .switchIfEmpty(Mono.defer(() -> notFound(StandardErrorCodes.KERBEROS_REALM_NOT_FOUND, id)));
    }

    public Mono<ServerResponse> updateRealm(ServerRequest request) {
        String id = request.pathVariable("realm_id");
        return this.tenants.getTenant(request)
                .flatMap(tenant -> this.manager.updateRealm(tenant, id, current -> patched(request, view(current))))
                .flatMap(realm -> ServerResponse.ok().contentType(DATA_KERBEROS_REALM).bodyValue(view(realm)))
                .switchIfEmpty(Mono.defer(() -> notFound(StandardErrorCodes.KERBEROS_REALM_NOT_FOUND, id)));
    }

    public Mono<ServerResponse> deleteRealm(ServerRequest request) {
        String id = request.pathVariable("realm_id");
        return this.tenants.getTenant(request)
                .flatMap(tenant -> this.manager.deleteRealm(tenant, id))
                .flatMap(deleted -> ServerResponse.noContent().build())
                .switchIfEmpty(Mono.defer(() -> notFound(StandardErrorCodes.KERBEROS_REALM_NOT_FOUND, id)));
    }

    // --- /projects/{projectId}/kerberos-identities ------------------------------------------------------------------

    /** Le projet se lit d'abord ({@code /project/read}, sinon 403 ; absent : 404), comme pour les connexions. */
    private Mono<ServerResponse> withProject(ServerRequest request, BiFunction<Tenant, Project, Mono<ServerResponse>> then) {
        String projectId = request.pathVariable("project_id");
        return this.tenants.getTenant(request)
                .flatMap(tenant -> this.projects.findProjectById(tenant, projectId)
                        .flatMap(project -> then.apply(tenant, project))
                        .switchIfEmpty(Mono.defer(() -> notFound(StandardErrorCodes.PROJECT_NOT_FOUND, projectId))));
    }

    public Mono<ServerResponse> findIdentities(ServerRequest request) {
        return withProject(request, (tenant, project) -> this.manager.findIdentities(tenant, project)
                .map(KerberosIdentityHandler::view).collectList()
                .flatMap(list -> ServerResponse.ok().contentType(DATA_KERBEROS_IDENTITY).bodyValue(list)));
    }

    public Mono<ServerResponse> createIdentity(ServerRequest request) {
        return withProject(request, (tenant, project) -> this.manager.createIdentity(tenant, project, request.bodyToMono(BODY))
                .flatMap(identity -> ServerResponse.created(request.uriBuilder().pathSegment(identity.getId()).build())
                        .contentType(DATA_KERBEROS_IDENTITY).bodyValue(view(identity))));
    }

    public Mono<ServerResponse> findIdentityById(ServerRequest request) {
        String id = request.pathVariable("identity_id");
        return withProject(request, (tenant, project) -> this.manager.findIdentity(tenant, project, id)
                .flatMap(identity -> ServerResponse.ok().contentType(DATA_KERBEROS_IDENTITY).bodyValue(view(identity)))
                .switchIfEmpty(Mono.defer(() -> notFound(StandardErrorCodes.KERBEROS_IDENTITY_NOT_FOUND, id))));
    }

    public Mono<ServerResponse> updateIdentity(ServerRequest request) {
        String id = request.pathVariable("identity_id");
        return withProject(request, (tenant, project) -> this.manager
                .updateIdentity(tenant, project, id, current -> patched(request, view(current)))
                .flatMap(identity -> ServerResponse.ok().contentType(DATA_KERBEROS_IDENTITY).bodyValue(view(identity)))
                .switchIfEmpty(Mono.defer(() -> notFound(StandardErrorCodes.KERBEROS_IDENTITY_NOT_FOUND, id))));
    }

    public Mono<ServerResponse> deleteIdentity(ServerRequest request) {
        String id = request.pathVariable("identity_id");
        return withProject(request, (tenant, project) -> this.manager.deleteIdentity(tenant, project, id)
                .flatMap(deleted -> ServerResponse.noContent().build())
                .switchIfEmpty(Mono.defer(() -> notFound(StandardErrorCodes.KERBEROS_IDENTITY_NOT_FOUND, id))));
    }
}
