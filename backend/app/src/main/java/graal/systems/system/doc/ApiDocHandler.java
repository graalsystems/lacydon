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
 * The interactive documentation of the contract (debt 24, decision D3 of 2026-10-27), under
 * {@code /api/v1/docs}: the page, its files and the OpenAPI document, all served by graal-api, on the
 * same origin as the console (ADR 0006), without a CDN.
 *
 * <ul>
 *   <li>{@code GET /api/v1/docs} and {@code GET /api/v1/docs/assets/{asset}}: public (the page and the
 *       Swagger UI distribution say nothing about the installation), closed list
 *       ({@link ApiDocAssets});</li>
 *   <li>{@code GET /api/v1/docs/openapi.json}: the contract ({@link ApiDocContract}), behind a token,
 *       unless the operator publishes the documentation ({@code graal.system.api-docs.public}, see
 *       {@code GraalSecurityConfig}).</li>
 * </ul>
 *
 * <p>Each response carries its own policy: {@code default-src 'none'}, scripts, styles and connections
 * to {@code 'self'} only (nothing external can be loaded, even through a contract description
 * rendered as Markdown), {@code frame-ancestors 'self'} and {@code X-Frame-Options: SAMEORIGIN} (the console
 * embeds it; no other site). The headers set here win over Spring Security's, which
 * only writes a header if it is absent from the response ({@code ApiDocsContextTest} measures it).</p>
 */
@Component
public class ApiDocHandler {

    /**
     * {@code style-src 'unsafe-inline'}: Swagger UI sets {@code style} attributes (React); no inline
     * script is allowed, nor {@code eval}. {@code img-src data:}: the icons of its stylesheet.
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
        // Never in a shared cache: behind a token by default.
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
