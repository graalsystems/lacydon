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
import graal.systems.system.PublicBrand;
import graal.systems.system.Style;
import graal.systems.system.domain.LogoValidator;
import graal.systems.system.api.common.TenantWebArgumentResolver;
import graal.systems.system.port.TenantManagerInputPort;
import graal.systems.rest.JsonUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

@Slf4j
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class StyleHandler {

    private final TenantWebArgumentResolver tenantWebArgumentResolver;
    private final TenantManagerInputPort tenantManagerInputPort;
    private final ObjectMapper objectMapper;

    private Style applyPatchToTenant(JsonPatch patch, Style targetStyle) {
        return JsonUtils.applyPatch(this.objectMapper, patch, targetStyle, Style.class);
    }

    public Mono<ServerResponse> findStyleByTenantId(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.tenantManagerInputPort.findStyle(tenant)
                        .flatMap(m -> ServerResponse.ok()
                                .contentType(Constants.DATA_STYLE)
                                .bodyValue(m)
                        )
                );
    }

    /**
     * F9.11 (2026-10-11) : {@code GET /api/v1/domains/{host}}, PUBLIC — la console servie sur un domaine
     * personnalise y lit son locataire et son realm, comme {@code /tenants/{id}?attribute=realm} (memes
     * champs publics, rien de plus). 404 pour un domaine inconnu.
     */
    public Mono<ServerResponse> findTenantByDomain(ServerRequest request) {
        String host = request.pathVariable("host");
        return this.tenantManagerInputPort.findTenantByDomain(host)
                .flatMap(t -> this.tenantManagerInputPort.findStyle(t)
                        .map(style -> PublicBrand.of(style, t.getId()))
                        .defaultIfEmpty(java.util.Map.of())
                        .flatMap(brand -> ServerResponse.ok()
                                .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                                .bodyValue(domainLookup(t.getId(), t.getRealm(), host, brand))))
                .switchIfEmpty(ServerResponse.status(org.springframework.http.HttpStatus.NOT_FOUND)
                        .contentType(Constants.DATA_ERROR)
                        .bodyValue(graal.systems.system.StandardErrorCodes.DOMAIN_NOT_FOUND.getError(host)));
    }

    /**
     * Marque blanche (2026-11-17) : {@code GET /api/v1/brand/{tenant}/logo}, PUBLIC — le logo televerse du
     * locataire, servi par l'origine de la console (CSP {@code img-src 'self'}), lu avant toute connexion
     * par un {@code <img>} qui ne porte aucun jeton. Contenu inerte (valide a l'ecriture) ET defendu a la
     * lecture : {@code nosniff} et une CSP {@code default-src 'none'} propre a la reponse. ETag = empreinte.
     */
    public Mono<ServerResponse> findLogo(ServerRequest request) {
        String tenant = request.pathVariable("tenant");
        return this.tenantManagerInputPort.findLogo(tenant)
                .flatMap(logo -> {
                    String etag = "\"" + logo.sha256() + "\"";
                    if (request.headers().header("If-None-Match").contains(etag)) {
                        return ServerResponse.status(org.springframework.http.HttpStatus.NOT_MODIFIED).header("ETag", etag).build();
                    }
                    return ServerResponse.ok()
                            .contentType(org.springframework.http.MediaType.parseMediaType(logo.contentType()))
                            .header("ETag", etag)
                            .header("Cache-Control", "public, max-age=300")
                            .header("X-Content-Type-Options", "nosniff")
                            .header("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'; sandbox")
                            .bodyValue(logo.content());
                })
                .switchIfEmpty(ServerResponse.status(org.springframework.http.HttpStatus.NOT_FOUND)
                        .contentType(Constants.DATA_ERROR)
                        .bodyValue(graal.systems.system.StandardErrorCodes.LOGO_NOT_FOUND.getError(tenant)));
    }

    /** {@code PUT /api/v1/style/logo} : le corps EST l'image ({@code image/png} ou {@code image/svg+xml}), bornee. */
    public Mono<ServerResponse> putLogo(ServerRequest request) {
        String contentType = request.headers().contentType().map(org.springframework.http.MediaType::toString).orElse("");
        if (request.headers().contentLength().orElse(0L) > LogoValidator.MAX_BYTES) {
            return Mono.error(graal.systems.system.StandardErrorCodes.STYLE_INVALID.wrapAsException(tooLarge()));
        }
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> org.springframework.core.io.buffer.DataBufferUtils
                        .join(request.bodyToFlux(org.springframework.core.io.buffer.DataBuffer.class), LogoValidator.MAX_BYTES + 1)
                        .map(buffer -> {
                            try {
                                byte[] bytes = new byte[buffer.readableByteCount()];
                                buffer.read(bytes);
                                return bytes;
                            } finally {
                                org.springframework.core.io.buffer.DataBufferUtils.release(buffer);
                            }
                        })
                        .defaultIfEmpty(new byte[0])
                        .onErrorMap(org.springframework.core.io.buffer.DataBufferLimitException.class,
                                e -> graal.systems.system.StandardErrorCodes.STYLE_INVALID.wrapAsException(tooLarge()))
                        .flatMap(bytes -> this.tenantManagerInputPort.putLogo(tenant, contentType, bytes))
                        .flatMap(style -> ServerResponse.ok().contentType(Constants.DATA_STYLE).bodyValue(style)));
    }

    /** {@code DELETE /api/v1/style/logo} : retire le logo televerse (et le {@code logo_url} qui y pointait). */
    public Mono<ServerResponse> deleteLogo(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(this.tenantManagerInputPort::deleteLogo)
                .flatMap(style -> ServerResponse.ok().contentType(Constants.DATA_STYLE).bodyValue(style));
    }

    private static String tooLarge() {
        return "the logo is larger than " + LogoValidator.MAX_BYTES / 1024 + " KiB";
    }

    /**
     * Réponse du lookup PUBLIC par domaine : ordre fixe et une absence non écrite. {@code Map.of} levait sur
     * une valeur nulle et changeait d'ordre d'une JVM à l'autre (même défaut que le lookup du realm,
     * 2026-11-04, {@code PublicTenantLookupContextTest}).
     */
    static java.util.Map<String, Object> domainLookup(String id, String realm, String host, java.util.Map<String, String> brand) {
        java.util.Map<String, Object> body = new java.util.LinkedHashMap<>();
        if (id != null) {
            body.put("id", id);
        }
        if (realm != null) {
            body.put("realm", realm);
        }
        body.put("domain", host.trim().toLowerCase(java.util.Locale.ROOT));
        // Marque blanche avant connexion (2026-11-17) : uniquement les champs publics (PublicBrand), omis si vides.
        if (brand != null && !brand.isEmpty()) {
            body.put("brand", brand);
        }
        return body;
    }

    public Mono<ServerResponse> updateStyle(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.tenantManagerInputPort.findStyle(tenant)
                                .flatMap(style ->
                                        request.bodyToMono(JsonNode.class)
                                                .map(JsonUtils::toJsonPatch)
                                                .flatMap(p ->
                                                        this.tenantManagerInputPort.updateStyle(tenant, style, applyPatchToTenant(p, style))
                                                                .flatMap(e -> ServerResponse.ok()
                                                                        .contentType(Constants.DATA_STYLE)
                                                                        .bodyValue(e))))
                );
    }
}
