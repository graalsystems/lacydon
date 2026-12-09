package graal.systems.iam.scim;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.ConflictException;
import graal.systems.core.InternalException;
import graal.systems.core.NothingWrittenException;
import graal.systems.core.Tenant;
import graal.systems.iam.AuditAction;
import graal.systems.iam.ScimException;
import graal.systems.iam.ScimGroup;
import graal.systems.iam.ScimGroupChange;
import graal.systems.iam.ScimUser;
import graal.systems.iam.port.ScimManagerInputPort;
import graal.systems.security.audit.AuditTrail;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.util.UriComponentsBuilder;
import reactor.core.publisher.Mono;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Le serveur SCIM 2.0 d'un locataire (ADR 0121 §1), sous {@code /api/v1/scim/v2/{tenantId}} : {@code Users},
 * {@code Groups}, {@code ServiceProviderConfig}, {@code ResourceTypes}, {@code Schemas}.
 *
 * <p>Hors du schéma JWT (la chaîne de sécurité laisse la route publique, comme le webhook d'un déclencheur) : c'est
 * ICI que {@code Authorization: Bearer <jeton SCIM du locataire>} est exigé. Tout refus d'authentification rend le
 * MÊME 401. Corps borné à {@value #MAX_BODY} octets, pages à {@value #MAX_COUNT} ressources. Réponses
 * {@code application/scim+json} ; erreurs au format {@code urn:ietf:params:scim:api:messages:2.0:Error}.</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class ScimHandler {

    public static final MediaType SCIM_JSON = MediaType.parseMediaType("application/scim+json;charset=UTF-8");
    static final int MAX_BODY = 1024 * 1024;
    static final int MAX_COUNT = 100;
    /** Le principal du journal d'audit d'une écriture SCIM (ADR 0121 §7). */
    static final String AUDIT_PRINCIPAL = "scim";

    private final ScimManagerInputPort scim;
    private final JsonMapper jsonMapper;

    // --- utilisateurs ------------------------------------------------------------------------------------------

    public Mono<ServerResponse> findUsers(ServerRequest request) {
        return authenticated(request, tenant -> {
            ScimFilter filter = ScimFilter.parse(request.queryParam("filter").orElse(null));
            Predicate<ScimUser> matches = userFilter(filter);
            return this.scim.findUsers(tenant)
                    .filter(matches)
                    .sort(Comparator.comparing(ScimUser::created, Comparator.nullsFirst(Comparator.naturalOrder()))
                            .thenComparing(ScimUser::id))
                    .collectList()
                    .flatMap(users -> page(request, users, user -> ScimJson.user(user, usersUri(request) + "/" + user.id())));
        });
    }

    static Predicate<ScimUser> userFilter(ScimFilter filter) {
        if (filter == null) {
            return user -> true;
        }
        String value = filter.value();
        return switch (filter.attribute()) {
            // userName : le nom SCIM, ou l'adresse (un compte venu par SSO porte souvent l'UPN comme adresse).
            case "username" -> user -> value.equalsIgnoreCase(user.userName()) || value.equalsIgnoreCase(user.email());
            case "externalid" -> user -> value.equalsIgnoreCase(user.externalId());
            case "id" -> user -> value.equals(user.id());
            case "emails.value", "emails" -> user -> value.equalsIgnoreCase(user.email());
            case "displayname" -> user -> value.equalsIgnoreCase(user.displayName());
            case "active" -> user -> value.equals(String.valueOf(user.active() == null || user.active()));
            default -> throw ScimException.invalidFilter("Unsupported filter attribute " + filter.attribute());
        };
    }

    public Mono<ServerResponse> findUser(ServerRequest request) {
        String id = request.pathVariable("userId");
        return authenticated(request, tenant -> this.scim.findUser(tenant, id)
                .switchIfEmpty(Mono.error(() -> ScimException.notFound("User " + id)))
                .flatMap(user -> ok(ScimJson.user(user, usersUri(request) + "/" + user.id()))));
    }

    public Mono<ServerResponse> createUser(ServerRequest request) {
        return authenticated(request, tenant -> body(request)
                .map(ScimJson::user)
                .flatMap(user -> this.scim.createUser(tenant, user))
                .flatMap(user -> {
                    String location = usersUri(request) + "/" + user.id();
                    return ServerResponse.created(URI.create(location)).contentType(SCIM_JSON).bodyValue(ScimJson.user(user, location));
                }));
    }

    public Mono<ServerResponse> replaceUser(ServerRequest request) {
        String id = request.pathVariable("userId");
        return authenticated(request, tenant -> body(request)
                .map(ScimJson::user)
                .flatMap(user -> this.scim.replaceUser(tenant, id, user))
                .switchIfEmpty(Mono.error(() -> ScimException.notFound("User " + id)))
                .flatMap(user -> ok(ScimJson.user(user, usersUri(request) + "/" + user.id()))));
    }

    public Mono<ServerResponse> patchUser(ServerRequest request) {
        String id = request.pathVariable("userId");
        return authenticated(request, tenant -> body(request)
                .flatMap(patch -> this.scim.findUser(tenant, id)
                        .switchIfEmpty(Mono.error(() -> ScimException.notFound("User " + id)))
                        .map(current -> ScimPatch.user(current, patch))
                        .flatMap(next -> this.scim.replaceUser(tenant, id, next)))
                .switchIfEmpty(Mono.error(() -> ScimException.notFound("User " + id)))
                .flatMap(user -> ok(ScimJson.user(user, usersUri(request) + "/" + user.id()))));
    }

    public Mono<ServerResponse> deleteUser(ServerRequest request) {
        String id = request.pathVariable("userId");
        return authenticated(request, tenant -> this.scim.deleteUser(tenant, id)
                .switchIfEmpty(Mono.error(() -> ScimException.notFound("User " + id)))
                .then(ServerResponse.noContent().build()));
    }

    // --- groupes -----------------------------------------------------------------------------------------------

    public Mono<ServerResponse> findGroups(ServerRequest request) {
        return authenticated(request, tenant -> {
            ScimFilter filter = ScimFilter.parse(request.queryParam("filter").orElse(null));
            Predicate<ScimGroup> matches = groupFilter(filter);
            boolean members = withMembers(request);
            return this.scim.findGroups(tenant, members)
                    .filter(matches)
                    .sort(Comparator.comparing(ScimGroup::created, Comparator.nullsFirst(Comparator.naturalOrder()))
                            .thenComparing(ScimGroup::id))
                    .collectList()
                    .flatMap(groups -> page(request, groups, group -> ScimJson.group(group, groupsUri(request) + "/" + group.id(), usersUri(request))));
        });
    }

    static Predicate<ScimGroup> groupFilter(ScimFilter filter) {
        if (filter == null) {
            return group -> true;
        }
        String value = filter.value();
        return switch (filter.attribute()) {
            case "displayname" -> group -> value.equalsIgnoreCase(group.displayName());
            case "externalid" -> group -> value.equalsIgnoreCase(group.externalId());
            case "id" -> group -> value.equals(group.id());
            default -> throw ScimException.invalidFilter("Unsupported filter attribute " + filter.attribute());
        };
    }

    /** Les membres, sauf {@code excludedAttributes=members} (Entra) ou une liste {@code attributes} qui les omet. */
    static boolean withMembers(ServerRequest request) {
        String excluded = request.queryParam("excludedAttributes").orElse("");
        for (String attribute : excluded.split(",")) {
            if ("members".equalsIgnoreCase(ScimFilter.normalize(attribute.trim()))) {
                return false;
            }
        }
        String attributes = request.queryParam("attributes").orElse("");
        if (!attributes.isBlank()) {
            for (String attribute : attributes.split(",")) {
                if ("members".equalsIgnoreCase(ScimFilter.normalize(attribute.trim()))) {
                    return true;
                }
            }
            return false;
        }
        return true;
    }

    public Mono<ServerResponse> findGroup(ServerRequest request) {
        String id = request.pathVariable("groupId");
        return authenticated(request, tenant -> this.scim.findGroup(tenant, id, withMembers(request))
                .switchIfEmpty(Mono.error(() -> ScimException.notFound("Group " + id)))
                .flatMap(group -> ok(ScimJson.group(group, groupsUri(request) + "/" + group.id(), usersUri(request)))));
    }

    public Mono<ServerResponse> createGroup(ServerRequest request) {
        return authenticated(request, tenant -> body(request)
                .map(ScimJson::group)
                .flatMap(group -> this.scim.createGroup(tenant, group))
                .flatMap(group -> {
                    String location = groupsUri(request) + "/" + group.id();
                    return ServerResponse.created(URI.create(location)).contentType(SCIM_JSON)
                            .bodyValue(ScimJson.group(group, location, usersUri(request)));
                }));
    }

    public Mono<ServerResponse> replaceGroup(ServerRequest request) {
        String id = request.pathVariable("groupId");
        return authenticated(request, tenant -> body(request)
                .map(ScimJson::group)
                .map(group -> {
                    if (group.displayName() == null || group.displayName().isBlank()) {
                        throw ScimException.invalidValue("displayName is required");
                    }
                    Set<String> members = new LinkedHashSet<>();
                    if (group.members() != null) {
                        group.members().forEach(m -> members.add(m.value()));
                    }
                    return new ScimGroupChange(group.displayName(), group.externalId() == null ? "" : group.externalId(),
                            members, Set.of(), Set.of());
                })
                .flatMap(change -> this.scim.updateGroup(tenant, id, change))
                .switchIfEmpty(Mono.error(() -> ScimException.notFound("Group " + id)))
                .flatMap(group -> ok(ScimJson.group(group, groupsUri(request) + "/" + group.id(), usersUri(request)))));
    }

    public Mono<ServerResponse> patchGroup(ServerRequest request) {
        String id = request.pathVariable("groupId");
        return authenticated(request, tenant -> body(request)
                .map(ScimPatch::group)
                .flatMap(change -> this.scim.updateGroup(tenant, id, change))
                .switchIfEmpty(Mono.error(() -> ScimException.notFound("Group " + id)))
                .flatMap(group -> ok(ScimJson.group(group, groupsUri(request) + "/" + group.id(), usersUri(request)))));
    }

    public Mono<ServerResponse> deleteGroup(ServerRequest request) {
        String id = request.pathVariable("groupId");
        return authenticated(request, tenant -> this.scim.deleteGroup(tenant, id)
                .switchIfEmpty(Mono.error(() -> ScimException.notFound("Group " + id)))
                .then(ServerResponse.noContent().build()));
    }

    // --- découverte (RFC 7644 §4) ------------------------------------------------------------------------------

    public Mono<ServerResponse> serviceProviderConfig(ServerRequest request) {
        return authenticated(request, tenant -> ok(ScimDiscovery.serviceProviderConfig(base(request))));
    }

    public Mono<ServerResponse> resourceTypes(ServerRequest request) {
        return authenticated(request, tenant -> ok(ScimDiscovery.resourceTypes(base(request))));
    }

    public Mono<ServerResponse> schemas(ServerRequest request) {
        return authenticated(request, tenant -> ok(ScimDiscovery.schemas(base(request))));
    }

    // --- commun ------------------------------------------------------------------------------------------------

    /**
     * Authentifie, note l'acteur {@code scim} au journal d'audit de la requête, puis sert. Toute erreur SCIM ou de
     * domaine rend une erreur SCIM ; une base indisponible (503/504) et une panne restent au gestionnaire global.
     */
    private Mono<ServerResponse> authenticated(ServerRequest request, Function<Tenant, Mono<ServerResponse>> action) {
        String tenantId = request.pathVariable("tenantId");
        return this.scim.authenticate(tenantId, request.headers().firstHeader(HttpHeaders.AUTHORIZATION))
                .flatMap(tenant -> AuditTrail.markActor(new AuditTrail.Actor(tenant.getId(), AuditAction.SCIM, AUDIT_PRINCIPAL, AuditAction.SCIM))
                        .then(Mono.defer(() -> action.apply(tenant))))
                .onErrorResume(ScimHandler::isScimError, error -> error(scimError(error)));
    }

    private static boolean isScimError(Throwable error) {
        return error instanceof ScimException || error instanceof InternalException || error instanceof DataBufferLimitException;
    }

    static ScimException scimError(Throwable error) {
        if (error instanceof ScimException scim) {
            return scim;
        }
        if (error instanceof DataBufferLimitException) {
            return new ScimException(413, null, "The body is larger than " + MAX_BODY + " bytes");
        }
        InternalException internal = (InternalException) error;
        String code = internal.getError() == null ? null : internal.getError().getCode();
        String message = internal.getError() == null ? null : internal.getError().getMessage();
        if (internal instanceof ConflictException) {
            return ScimException.uniqueness(message);
        }
        if (internal instanceof NothingWrittenException) {
            return new ScimException(404, null, message);
        }
        if (code != null && code.endsWith("_FAILED")) {
            // Le serveur d'identité a refusé ou n'a pas répondu : une panne de notre côté, que le client réessaie.
            log.warn("SCIM : {} ({})", code, message);
            return new ScimException(500, null, message);
        }
        return ScimException.invalidValue(message);
    }

    private Mono<ServerResponse> error(ScimException error) {
        ServerResponse.BodyBuilder builder = ServerResponse.status(error.getStatus()).contentType(SCIM_JSON);
        if (error.getStatus() == 401) {
            builder.header(HttpHeaders.WWW_AUTHENTICATE, "Bearer realm=\"scim\"");
        }
        return builder.bodyValue(ScimJson.error(error));
    }

    private Mono<JsonNode> body(ServerRequest request) {
        return DataBufferUtils.join(request.bodyToFlux(DataBuffer.class), MAX_BODY)
                .map(buffer -> {
                    byte[] bytes = new byte[buffer.readableByteCount()];
                    buffer.read(bytes);
                    DataBufferUtils.release(buffer);
                    return bytes;
                })
                .defaultIfEmpty(new byte[0])
                .map(bytes -> {
                    if (bytes.length == 0) {
                        throw ScimException.invalidSyntax("A JSON body is required");
                    }
                    try {
                        return this.jsonMapper.readTree(bytes);
                    } catch (JacksonException e) {
                        throw ScimException.invalidSyntax("The body is not valid JSON");
                    }
                });
    }

    private static Mono<ServerResponse> ok(Object body) {
        return ServerResponse.ok().contentType(SCIM_JSON).bodyValue(body);
    }

    /** {@code startIndex} (à partir de 1) et {@code count} (au plus {@value #MAX_COUNT}). */
    private static <T> Mono<ServerResponse> page(ServerRequest request, List<T> all, Function<T, Map<String, Object>> render) {
        int startIndex = Math.max(1, integer(request, "startIndex", 1));
        int count = Math.min(MAX_COUNT, Math.max(0, integer(request, "count", MAX_COUNT)));
        int from = Math.min(all.size(), startIndex - 1);
        int to = Math.min(all.size(), from + count);
        List<Map<String, Object>> resources = all.subList(from, to).stream().map(render).toList();
        return ok(ScimJson.list(resources, all.size(), startIndex));
    }

    private static int integer(ServerRequest request, String name, int defaultValue) {
        String value = request.queryParam(name).orElse(null);
        if (value == null || value.isBlank()) {
            return defaultValue;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            throw ScimException.invalidValue(name + " must be an integer");
        }
    }

    /** {@code <origine de la requête>/api/v1/scim/v2/<tenantId>} — l'identifiant est déjà vérifié par l'authentification. */
    static String base(ServerRequest request) {
        return UriComponentsBuilder.fromUri(request.uri())
                .replacePath("/api/v1/scim/v2/" + request.pathVariable("tenantId"))
                .replaceQuery(null)
                .fragment(null)
                .build()
                .toUriString();
    }

    private static String usersUri(ServerRequest request) {
        return base(request) + "/Users";
    }

    private static String groupsUri(ServerRequest request) {
        return base(request) + "/Groups";
    }
}
