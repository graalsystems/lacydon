package graal.systems.iam.scim;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.iam.ScimConfiguration;
import graal.systems.iam.StandardErrorCodes;
import graal.systems.iam.port.ScimManagerInputPort;
import graal.systems.iam.port.TenantManagerInputPort;
import graal.systems.rest.TenantUtils;
import lombok.RequiredArgsConstructor;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * L'administration SCIM d'un locataire (ADR 0121 §2) : JWT du locataire et {@code X-Tenant} comme toute l'API, droit
 * {@code /tenant/admin} vérifié par le domaine AVANT la lecture du corps. Le jeton n'est rendu qu'à sa création.
 */
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class ScimAdminHandler {

    private final ScimManagerInputPort scim;
    private final TenantManagerInputPort tenants;

    /**
     * L'origine publique de graal-api (même hôte que la console, ADR 0006), pour rendre l'URL complète du serveur SCIM
     * à coller dans Entra. Vide : seul le chemin est rendu.
     */
    @Value("${graal.iam.scim.public-url:${public.urls.console:}}")
    private String publicUrl;

    public Mono<ServerResponse> findConfiguration(ServerRequest request) {
        return tenant(request).flatMap(tenant -> this.scim.findConfiguration(tenant)
                .flatMap(configuration -> ok(view(configuration))));
    }

    public Mono<ServerResponse> updateConfiguration(ServerRequest request) {
        // Le droit d'abord (un corps invalide d'un non-administrateur rend 403, pas 400) : le domaine le vérifie,
        // et la lecture du corps n'a lieu qu'ensuite.
        return tenant(request).flatMap(tenant -> this.scim.findConfiguration(tenant)
                .then(request.bodyToMono(JsonNode.class).defaultIfEmpty(tools.jackson.databind.node.JsonNodeFactory.instance.objectNode()))
                .flatMap(body -> {
                    JsonNode provider = body.get("identity_provider_id");
                    String value = provider == null || provider.isNull() ? null : provider.asString();
                    return this.scim.updateConfiguration(tenant, value);
                })
                .flatMap(configuration -> ok(view(configuration))));
    }

    public Mono<ServerResponse> rotateToken(ServerRequest request) {
        return tenant(request).flatMap(tenant -> this.scim.rotateToken(tenant)
                .flatMap(token -> {
                    Map<String, Object> json = new LinkedHashMap<>();
                    json.put("token", token.token());
                    json.put("configuration", view(token.configuration()));
                    return ok(json);
                }));
    }

    public Mono<ServerResponse> deleteConfiguration(ServerRequest request) {
        return tenant(request).flatMap(tenant -> this.scim.deleteConfiguration(tenant)
                .then(ServerResponse.noContent().build()));
    }

    private Mono<Tenant> tenant(ServerRequest request) {
        return Mono.fromCallable(() -> TenantUtils.getTenantId(request, false, false))
                .flatMap(id -> this.tenants.findTenantById(id)
                        .switchIfEmpty(Mono.error(() -> StandardErrorCodes.TENANT_NOT_FOUND.wrapAsException(id))));
    }

    private Map<String, Object> view(ScimConfiguration configuration) {
        String path = "/api/v1/scim/v2/" + configuration.tenantId();
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("tenant_id", configuration.tenantId());
        json.put("armed", configuration.armed());
        json.put("path", path);
        String origin = StringUtils.removeEnd(StringUtils.trimToEmpty(this.publicUrl), "/");
        if (!origin.isEmpty()) {
            json.put("url", origin + path);
        }
        put(json, "identity_provider_id", configuration.identityProviderId());
        put(json, "token_last4", configuration.armed() ? configuration.tokenLast4() : null);
        put(json, "created", configuration.created());
        put(json, "updated", configuration.updated());
        put(json, "token_rotated", configuration.armed() ? configuration.tokenRotated() : null);
        put(json, "last_used", configuration.lastUsed());
        return json;
    }

    private static void put(Map<String, Object> json, String key, Object value) {
        if (value != null) {
            json.put(key, value instanceof java.time.Instant instant ? instant.toString() : value);
        }
    }

    private static Mono<ServerResponse> ok(Object body) {
        return ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValue(body);
    }
}
