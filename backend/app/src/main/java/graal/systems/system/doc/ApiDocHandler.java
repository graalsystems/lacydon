package graal.systems.system.doc;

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

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.List;

/**
 * La documentation interactive du contrat (dette 24, décision D3 du 2026-10-27), sous
 * {@code /api/v1/docs} : la page, ses fichiers et le document OpenAPI, tous servis par graal-api, sur la
 * même origine que la console (ADR 0006), sans CDN.
 *
 * <ul>
 *   <li>{@code GET /api/v1/docs} et {@code GET /api/v1/docs/assets/{asset}} : publics (la page et la
 *       distribution Swagger UI ne disent rien de l'installation), liste fermée ({@link ApiDocAssets}) ;</li>
 *   <li>{@code GET /api/v1/docs/openapi.json} : le contrat ({@link ApiDocContract}), derrière un jeton,
 *       sauf si l'exploitant publie la documentation ({@code graal.system.api-docs.public}, voir
 *       {@code GraalSecurityConfig}).</li>
 * </ul>
 *
 * <p>Chaque réponse porte sa propre politique : {@code default-src 'none'}, scripts, styles et connexions
 * vers {@code 'self'} seulement (rien d'externe ne peut se charger, même par une description du contrat
 * rendue en Markdown), {@code frame-ancestors 'self'} et {@code X-Frame-Options: SAMEORIGIN} (la console
 * l'embarque ; aucun autre site). Les en-têtes posés ici gagnent sur ceux de Spring Security, qui
 * n'écrit un en-tête que s'il est absent de la réponse ({@code ApiDocsContextTest} le mesure).</p>
 */
@Component
public class ApiDocHandler {

    /**
     * {@code style-src 'unsafe-inline'} : Swagger UI pose des attributs {@code style} (React) ; aucun script
     * en ligne n'est admis, ni {@code eval}. {@code img-src data:} : les icônes de sa feuille de style.
     */
    static final String CSP = "default-src 'none'; script-src 'self'; style-src 'self' 'unsafe-inline'; "
            + "img-src 'self' data:; font-src 'self'; connect-src 'self'; frame-ancestors 'self'; "
            + "base-uri 'none'; form-action 'none'; object-src 'none'";

    private final ApiDocAssets assets;
    private final Mono<ApiDocAssets.Asset> contract;

    public ApiDocHandler() {
        this(ApiDocAssets.load(), Mono.fromCallable(() -> ApiDocAssets.asset(ApiDocContract.fromClasspath("/api/v1"),
                MediaType.APPLICATION_JSON)).subscribeOn(Schedulers.boundedElastic()).cache());
    }

    ApiDocHandler(ApiDocAssets assets, Mono<ApiDocAssets.Asset> contract) {
        this.assets = assets;
        this.contract = contract;
    }

    public Mono<ServerResponse> page(ServerRequest request) {
        return serve(request, this.assets.page(), "no-cache");
    }

    public Mono<ServerResponse> asset(ServerRequest request) {
        return this.assets.asset(request.pathVariable("asset"))
                .map(asset -> serve(request, asset, "public, max-age=600"))
                .orElseGet(() -> ServerResponse.status(HttpStatus.NOT_FOUND).headers(ApiDocHandler::secure).build());
    }

    public Mono<ServerResponse> contract(ServerRequest request) {
        // Jamais dans un cache partagé : derrière un jeton par défaut.
        return this.contract.flatMap(asset -> serve(request, asset, "private, no-cache"));
    }

    private static Mono<ServerResponse> serve(ServerRequest request, ApiDocAssets.Asset asset, String cacheControl) {
        List<String> ifNoneMatch = request.headers().header(HttpHeaders.IF_NONE_MATCH);
        if (ifNoneMatch.stream().anyMatch(value -> value.contains(asset.etag()))) {
            return ServerResponse.status(HttpStatus.NOT_MODIFIED)
                    .headers(headers -> {
                        secure(headers);
                        headers.setETag(asset.etag());
                        headers.setCacheControl(cacheControl);
                    })
                    .build();
        }
        boolean gzip = request.headers().header(HttpHeaders.ACCEPT_ENCODING).stream()
                .anyMatch(value -> value.toLowerCase(java.util.Locale.ROOT).contains("gzip"));
        byte[] body = gzip ? asset.gzip() : asset.bytes();
        return ServerResponse.ok()
                .contentType(asset.mediaType())
                .headers(headers -> {
                    secure(headers);
                    headers.setETag(asset.etag());
                    headers.setCacheControl(cacheControl);
                    headers.add(HttpHeaders.VARY, HttpHeaders.ACCEPT_ENCODING);
                    if (gzip) {
                        headers.set(HttpHeaders.CONTENT_ENCODING, "gzip");
                    }
                    headers.setContentLength(body.length);
                })
                .bodyValue(body);
    }

    static void secure(HttpHeaders headers) {
        headers.set("Content-Security-Policy", CSP);
        headers.set("X-Frame-Options", "SAMEORIGIN");
        headers.set("X-Content-Type-Options", "nosniff");
        headers.set("Referrer-Policy", "no-referrer");
        headers.set("Cross-Origin-Resource-Policy", "same-origin");
    }
}
