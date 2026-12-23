package graal.systems.system.api;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.KdcProxyMessage;
import graal.systems.system.KdcRateLimits;
import graal.systems.system.ManagedKdc;
import graal.systems.system.ManagedKdcPrincipal;
import graal.systems.system.ManagedKdcUserIssue;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.api.common.TenantWebArgumentResolver;
import graal.systems.system.port.ManagedKdcManagerInputPort;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * {@code /kerberos/kdc}: the tenant's MANAGED Kerberos KDC (lot KG1). The body is passed UNREAD to the
 * domain, which checks {@code /tenant/admin} before reading it. The views are written here, field by field,
 * without empty values (NON_EMPTY): never the id of the sealed secret of the root key.
 */
@Component
public class ManagedKdcHandler {

    private static final ParameterizedTypeReference<Map<String, Object>> BODY = new ParameterizedTypeReference<>() {
    };

    private final ManagedKdcManagerInputPort manager;
    private final TenantWebArgumentResolver tenants;

    public ManagedKdcHandler(ManagedKdcManagerInputPort manager, TenantWebArgumentResolver tenants) {
        this.manager = manager;
        this.tenants = tenants;
    }

    static Map<String, Object> view(ManagedKdc kdc) {
        Map<String, Object> view = new LinkedHashMap<>();
        put(view, "id", kdc.getId());
        put(view, "realm", kdc.getRealm());
        put(view, "infrastructure_id", kdc.getInfrastructureId());
        put(view, "state", kdc.getState());
        put(view, "host", kdc.getHost());
        view.put("port", ManagedKdc.PORT);
        if (kdc.isSsoUsers()) {
            view.put("sso_users", true);
        }
        put(view, "created", kdc.getCreated() == null ? null : kdc.getCreated().toString());
        // Lot DK1 (ADR 0125) : the last round of the users' synchronisation and the persons the KDC does not publish
        // (NON_EMPTY : absent before the first round). Never the sub of a person.
        if (kdc.getUsersSyncedAt() != null || (kdc.getUserIssues() != null && !kdc.getUserIssues().isEmpty())) {
            Map<String, Object> sync = new LinkedHashMap<>();
            put(sync, "synced_at", kdc.getUsersSyncedAt() == null ? null : kdc.getUsersSyncedAt().toString());
            java.util.List<Map<String, Object>> issues = new java.util.ArrayList<>();
            for (ManagedKdcUserIssue issue : kdc.getUserIssues() == null ? java.util.List.<ManagedKdcUserIssue>of() : kdc.getUserIssues()) {
                Map<String, Object> one = new LinkedHashMap<>();
                put(one, "user_id", issue.getUserId());
                put(one, "name", issue.getName());
                put(one, "reason", issue.getReason());
                put(one, "since", issue.getSince() == null ? null : issue.getSince().toString());
                issues.add(one);
            }
            if (!issues.isEmpty()) {
                sync.put("issues", issues);
            }
            view.put("user_sync", sync);
        }
        return view;
    }

    static Map<String, Object> view(ManagedKdcPrincipal p) {
        Map<String, Object> view = new LinkedHashMap<>();
        put(view, "id", p.getId());
        put(view, "name", p.getName());
        put(view, "principal", p.getPrincipal());
        put(view, "kind", p.getKind());
        put(view, "project_id", p.getProjectId());
        put(view, "user_subject", p.getUserSubject());
        if (p.isRetired()) {
            // Lot KG2c: only in the ?include_retired=true list (NON_EMPTY: absent otherwise).
            view.put("retired", true);
            // Lot DK1 : who revoked it — admin (only the administrator puts it back), directory (back at the person's
            // reactivation), deleted (the account is gone from Keycloak).
            put(view, "revoked_by", p.revokedBy());
        }
        view.put("kvno", p.getKvno());
        put(view, "created", p.getCreated() == null ? null : p.getCreated().toString());
        return view;
    }

    private static void put(Map<String, Object> view, String key, Object value) {
        if (value != null) {
            view.put(key, value);
        }
    }

    private static Mono<ServerResponse> notFound(StandardErrorCodes code, Object... args) {
        return ServerResponse.status(HttpStatus.NOT_FOUND).contentType(Constants.DATA_ERROR).bodyValue(code.getError(args));
    }

    public Mono<ServerResponse> find(ServerRequest request) {
        return this.tenants.getTenant(request)
                .flatMap(this.manager::findKdc)
                .flatMap(kdc -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValue(view(kdc)))
                .switchIfEmpty(Mono.defer(() -> notFound(StandardErrorCodes.KERBEROS_KDC_NOT_FOUND)));
    }

    public Mono<ServerResponse> create(ServerRequest request) {
        return this.tenants.getTenant(request)
                .flatMap(tenant -> this.manager.createKdc(tenant, request.bodyToMono(BODY)))
                .flatMap(kdc -> ServerResponse.status(HttpStatus.CREATED).contentType(MediaType.APPLICATION_JSON).bodyValue(view(kdc)));
    }

    public Mono<ServerResponse> delete(ServerRequest request) {
        return this.tenants.getTenant(request)
                .flatMap(this.manager::deleteKdc)
                .flatMap(deleted -> ServerResponse.noContent().build())
                .switchIfEmpty(Mono.defer(() -> notFound(StandardErrorCodes.KERBEROS_KDC_NOT_FOUND)));
    }

    public Mono<ServerResponse> update(ServerRequest request) {
        return this.tenants.getTenant(request)
                .flatMap(tenant -> this.manager.updateKdc(tenant, request.bodyToMono(BODY)))
                .flatMap(kdc -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValue(view(kdc)));
    }

    static Map<String, Object> view(ManagedKdcManagerInputPort.ClientConfig config) {
        Map<String, Object> view = new LinkedHashMap<>();
        put(view, "realm", config.realm());
        put(view, "kdc", config.kdc());
        // proxy_url (lot KG2c): absent without a public https URL of graal-api (NON_EMPTY).
        put(view, "proxy_url", config.proxyUrl());
        put(view, "ca_pem", config.caPem());
        put(view, "krb5_conf", config.krb5Conf());
        put(view, "principal", config.principal());
        return view;
    }

    public Mono<ServerResponse> clientConfig(ServerRequest request) {
        return this.tenants.getTenant(request)
                .flatMap(this.manager::clientConfig)
                .flatMap(config -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                        .header(HttpHeaders.CACHE_CONTROL, "no-store").bodyValue(view(config)));
    }

    public Mono<ServerResponse> certificate(ServerRequest request) {
        return this.tenants.getTenant(request)
                .flatMap(tenant -> this.manager.issueCertificate(tenant, request.bodyToMono(BODY)))
                .flatMap(c -> {
                    Map<String, Object> view = new LinkedHashMap<>();
                    view.put("principal", c.principal());
                    view.put("certificate_pem", c.certificatePem());
                    view.put("not_after", c.notAfter().toString());
                    return ServerResponse.ok().contentType(MediaType.APPLICATION_JSON)
                            .header(HttpHeaders.CACHE_CONTROL, "no-store").bodyValue(view);
                });
    }

    public Mono<ServerResponse> findPrincipals(ServerRequest request) {
        boolean includeRetired = "true".equalsIgnoreCase(request.queryParam("include_retired").orElse("false"));
        return this.tenants.getTenant(request)
                .flatMap(tenant -> this.manager.findPrincipals(tenant, includeRetired).map(ManagedKdcHandler::view).collectList())
                .flatMap(list -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValue(list));
    }

    public Mono<ServerResponse> createPrincipal(ServerRequest request) {
        return this.tenants.getTenant(request)
                .flatMap(tenant -> this.manager.createPrincipal(tenant, request.bodyToMono(BODY)))
                .flatMap(p -> ServerResponse.status(HttpStatus.CREATED).contentType(MediaType.APPLICATION_JSON).bodyValue(view(p)));
    }

    public Mono<ServerResponse> deletePrincipal(ServerRequest request) {
        String id = request.pathVariable("principalId");
        return this.tenants.getTenant(request)
                .flatMap(tenant -> this.manager.deletePrincipal(tenant, id))
                .flatMap(deleted -> ServerResponse.noContent().build())
                .switchIfEmpty(Mono.defer(() -> notFound(StandardErrorCodes.KERBEROS_PRINCIPAL_NOT_FOUND, id)));
    }

    public Mono<ServerResponse> rotatePrincipal(ServerRequest request) {
        String id = request.pathVariable("principalId");
        return this.tenants.getTenant(request)
                .flatMap(tenant -> this.manager.rotatePrincipal(tenant, id))
                .flatMap(p -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValue(view(p)));
    }

    public Mono<ServerResponse> keytab(ServerRequest request) {
        String id = request.pathVariable("principalId");
        return this.tenants.getTenant(request)
                .flatMap(tenant -> this.manager.keytab(tenant, id))
                .flatMap(bytes -> ServerResponse.ok().contentType(MediaType.APPLICATION_OCTET_STREAM)
                        .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"principal.keytab\"")
                        .header(HttpHeaders.CACHE_CONTROL, "no-store")
                        .bodyValue(bytes));
    }

    public Mono<ServerResponse> restorePrincipal(ServerRequest request) {
        String id = request.pathVariable("principalId");
        return this.tenants.getTenant(request)
                .flatMap(tenant -> this.manager.restorePrincipal(tenant, id))
                .flatMap(p -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValue(view(p)));
    }

    // --- inter-realm trusts (lot KG3) -------------------------------------------------------------------------------

    /** A trust, NEVER its password (it is only in the creation or rotation response). */
    static Map<String, Object> view(graal.systems.system.ManagedKdcTrust t) {
        String realm = t.getRealm();
        Map<String, Object> view = new LinkedHashMap<>();
        put(view, "id", t.getId());
        put(view, "partner_realm", t.getPartnerRealm());
        put(view, "direction", t.getDirection());
        put(view, "realm", realm);
        put(view, "principal", realm == null ? null : graal.systems.system.KerberosTrusts.principal(realm, t.getPartnerRealm()));
        view.put("kvno", t.getKvno());
        put(view, "previous_kvno", t.getPreviousKvno());
        view.put("enctypes", graal.systems.system.KerberosTrusts.ENCTYPES);
        put(view, "created", t.getCreated() == null ? null : t.getCreated().toString());
        put(view, "updated", t.getUpdated() == null ? null : t.getUpdated().toString());
        return view;
    }

    private static Mono<ServerResponse> trustSecret(HttpStatus status, ManagedKdcManagerInputPort.TrustSecret secret) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("trust", view(secret.trust()));
        body.put("trust_password", secret.trustPassword());
        put(body, "partner_krb5_conf", secret.partnerKrb5Conf());
        return ServerResponse.status(status).contentType(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.CACHE_CONTROL, "no-store").bodyValue(body);
    }

    public Mono<ServerResponse> findTrusts(ServerRequest request) {
        return this.tenants.getTenant(request)
                .flatMap(tenant -> this.manager.findTrusts(tenant).map(ManagedKdcHandler::view).collectList())
                .flatMap(list -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValue(list));
    }

    public Mono<ServerResponse> createTrust(ServerRequest request) {
        return this.tenants.getTenant(request)
                .flatMap(tenant -> this.manager.createTrust(tenant, request.bodyToMono(BODY)))
                .flatMap(secret -> trustSecret(HttpStatus.CREATED, secret));
    }

    public Mono<ServerResponse> deleteTrust(ServerRequest request) {
        String id = request.pathVariable("trustId");
        return this.tenants.getTenant(request)
                .flatMap(tenant -> this.manager.deleteTrust(tenant, id))
                .flatMap(deleted -> ServerResponse.noContent().build())
                .switchIfEmpty(Mono.defer(() -> notFound(StandardErrorCodes.KERBEROS_TRUST_NOT_FOUND, id)));
    }

    public Mono<ServerResponse> rotateTrust(ServerRequest request) {
        String id = request.pathVariable("trustId");
        // OPTIONAL body (keep_previous): a POST with no Content-Type and no body has none (otherwise WebFlux returns
        // 415). A body WITHOUT a Content-Type is refused (KG3 review no. 7: ignored, a keep_previous false after a
        // leak would have kept the leaked key) — the manager says so, after the permission.
        boolean typed = request.headers().contentType().isPresent();
        Mono<Map<String, Object>> body = typed ? request.bodyToMono(BODY)
                : DataBufferUtils.join(request.bodyToFlux(DataBuffer.class), 1024)
                .flatMap(buffer -> {
                    int n = buffer.readableByteCount();
                    DataBufferUtils.release(buffer);
                    return n == 0 ? Mono.<Map<String, Object>>empty()
                            : Mono.error(StandardErrorCodes.KERBEROS_TRUST_INVALID.wrapAsException("a body needs Content-Type: application/json"));
                })
                .onErrorMap(DataBufferLimitException.class,
                        e -> StandardErrorCodes.KERBEROS_TRUST_INVALID.wrapAsException("a body needs Content-Type: application/json"));
        return this.tenants.getTenant(request)
                .flatMap(tenant -> this.manager.rotateTrust(tenant, id, body))
                .flatMap(secret -> trustSecret(HttpStatus.OK, secret));
    }

    // --- the KKDCP relay (lot KG2c) ----------------------------------------------------------------------------------

    /** {@code application/kerberos} (MS-KKDCP §2.2.1). */
    public static final MediaType KERBEROS = MediaType.parseMediaType("application/kerberos");

    /**
     * The headers a browser sets on a request that a PAGE makes it send ({@code fetch}, {@code sendBeacon},
     * form) and that no KKDCP client sends. Captured with an HTTPS listener: MIT 1.20.1 (k5tls, 2026-12-05)
     * sends {@code Host}, {@code Cache-Control}, {@code Pragma}, {@code User-Agent: kerberos/1.0},
     * {@code Content-type}, {@code Content-Length}; Windows Server 2025 (2026-12-04) the same WITHOUT
     * {@code Content-Type}, plus {@code Connection} (ADR 0114, clarification of 2026-12-05).
     */
    static final java.util.List<String> BROWSER_HEADERS = java.util.List.of(HttpHeaders.ORIGIN, "Sec-Fetch-Mode", "Sec-Fetch-Site");

    /**
     * {@code POST /api/v1/kerberos/kdcproxy/{proxyId}}, WITHOUT a token (MS-KKDCP), in this order, BEFORE the
     * rate and without depending on the {@code proxyId} (the oracle-free order of
     * {@link ManagedKdcManagerInputPort#relay} stays intact):
     * <ol>
     *   <li>a BROWSER request ({@link #BROWSER_HEADERS}: {@code Origin}, {@code Sec-Fetch-Mode} or
     *       {@code Sec-Fetch-Site}, whatever the value): 400 {@code KERBEROS_KDC_PROXY_MESSAGE_INVALID}, fixed
     *       body. Without {@code Content-Type} (accepted for Windows), a page can have a valid request sent
     *       without preflight ({@code fetch} in {@code no-cors} of a {@code Uint8Array}, {@code sendBeacon} of a
     *       {@code Blob} without type): budget of the victim's address dispersed, relay of a self-hosted graal
     *       reached from the victim's intranet. 400 and not 415: the type has nothing to do with it (a 415 would
     *       send people looking for the {@code Content-Type}, the mistake of #998), and 400 is already in the
     *       contract with this code;</li>
     *   <li>{@code Content-Type}: {@code application/kerberos} or NONE (415 for any other type). The Windows
     *   KKDCP
     *       client sends none: measured on 2026-12-04 on Windows Server 2025 (build 26100.33730), the relay
     *       returned it 415 (ADR 0114, clarification of 2026-12-05 "KKDCP relay: absent Content-Type accepted
     *       (Windows), browser requests refused");</li>
     *   <li>body of {@value KdcProxyMessage#MAX_REQUEST} bytes at most (413, on {@code Content-Length} or read
     *       without exceeding when it is missing), then checked as a DER KDC-PROXY-MESSAGE (400) by the domain
     *       ({@link ManagedKdcManagerInputPort#relay}).</li>
     * </ol>
     * The caller's rate bucket comes from {@code X-Real-IP}, which the edge overwrites (rule 10: never
     * {@code X-Forwarded-For[0]}).
     */
    public Mono<ServerResponse> kdcProxy(ServerRequest request) {
        String proxyId = request.pathVariable("proxyId");
        for (String header : BROWSER_HEADERS) {
            if (!request.headers().header(header).isEmpty()) {
                return ServerResponse.status(HttpStatus.BAD_REQUEST).contentType(Constants.DATA_ERROR)
                        .bodyValue(StandardErrorCodes.KERBEROS_KDC_PROXY_MESSAGE_INVALID.getError("a browser request is not relayed"));
            }
        }
        java.util.Optional<MediaType> type = request.headers().contentType();
        if (type.isPresent() && !KERBEROS.equalsTypeAndSubtype(type.get())) {
            return ServerResponse.status(HttpStatus.UNSUPPORTED_MEDIA_TYPE).contentType(Constants.DATA_ERROR)
                    .bodyValue(StandardErrorCodes.KERBEROS_KDC_PROXY_MESSAGE_INVALID.getError("Content-Type must be application/kerberos"));
        }
        java.util.OptionalLong length = request.headers().contentLength();
        if (length.isPresent() && length.getAsLong() > KdcProxyMessage.MAX_REQUEST) {
            return tooLarge();
        }
        String clientKey = KdcRateLimits.clientKey(request.headers().firstHeader("X-Real-IP"));
        return DataBufferUtils.join(request.bodyToFlux(DataBuffer.class), KdcProxyMessage.MAX_REQUEST)
                .map(buffer -> {
                    byte[] bytes = new byte[buffer.readableByteCount()];
                    buffer.read(bytes);
                    DataBufferUtils.release(buffer);
                    return bytes;
                })
                .defaultIfEmpty(new byte[0])
                .flatMap(body -> this.manager.relay(proxyId, clientKey, body))
                .flatMap(reply -> ServerResponse.ok().contentType(KERBEROS)
                        .header(HttpHeaders.CACHE_CONTROL, "no-store")
                        .bodyValue(reply))
                .onErrorResume(DataBufferLimitException.class, e -> tooLarge());
    }

    private static Mono<ServerResponse> tooLarge() {
        return ServerResponse.status(HttpStatus.PAYLOAD_TOO_LARGE).contentType(Constants.DATA_ERROR)
                .bodyValue(StandardErrorCodes.KERBEROS_KDC_PROXY_MESSAGE_INVALID.getError("body longer than " + KdcProxyMessage.MAX_REQUEST + " bytes"));
    }
}
