package graal.systems.system.iceberg;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.nimbusds.jwt.JWTClaimsSet;
import io.netty.channel.ChannelOption;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.Ordered;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;
import reactor.netty.resources.ConnectionProvider;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Le relais de l'API Iceberg REST de Polaris par graal-api (ADR 0087, mode {@code rest}) :
 * {@code /iceberg/<locataire>/polaris/v1/**} → {@code <polaris>/api/catalog/v1/**}.
 *
 * <p><strong>Pourquoi</strong> : un run ne joint graal-api que par son Service (comme la façade en mode
 * {@code jdbc}) ; Polaris, lui, n'est ouvert qu'au namespace {@code graal-run}. Les runs d'une infrastructure
 * par kubeconfig (ADR 0088, autre namespace) ne le joignaient pas. Avec le relais, le bloc {@code catalog} du
 * jeton de run désigne graal-api, joignable partout où il l'est. Polaris ne sera FERMÉ aux runs qu'une fois
 * retirées les entrées 8181 de la politique réseau de base de l'exploitant (namespace graal-run) : les NetworkPolicy
 * s'additionnent. Seules les MÉTADONNÉES passent ici : les fichiers vont au RGW avec les identifiants vendus.</p>
 *
 * <p><strong>Ce qui passe</strong> :</p>
 * <ul>
 *   <li>un jeton émis par graal-api pour un RUN de CE locataire ({@link IcebergOidcIssuer#verify},
 *       {@link IcebergOidcEndpoints#claimsOf}) — jamais celui d'administration ({@code root}), ni celui de
 *       Trino ; Polaris revérifie le jeton et applique ses droits ;</li>
 *   <li>GET, HEAD, POST, DELETE sous {@code v1/} seulement : ni l'API de gestion, ni la santé ;</li>
 *   <li>le chemin RELAYÉ est exactement celui qui est contrôlé ({@code pathWithinApplication}, encodé) ; un
 *       préfixe de contexte (posé par {@code X-Forwarded-Prefix}, revue de sécurité du relais, point 1) rend 404 ;</li>
 *   <li>aucun segment {@code .}/{@code ..}, ni barre, point, anti-barre ou pour-cent encodés
 *       ({@code %2F}, {@code %2E}, {@code %5C}, {@code %25}), ni paramètre matriciel ({@code ;}) ;</li>
 *   <li>une seule valeur d'{@code Authorization}, celle qui a été vérifiée ; les autres en-têtes d'une liste
 *       BLANCHE, dans les deux sens ;</li>
 *   <li>un corps de {@value #MAX_BODY} octets au plus, de longueur déclarée ; un pool de connexions borné et
 *       un délai sur l'échange entier : quelques runs lents ne saturent pas le relais des autres ;</li>
 *   <li><strong>jamais une purge</strong> (ADR 0117, #446) : un {@code DELETE …/tables/<t>?purgeRequested=true}
 *       (pyiceberg {@code purge_table}, Spark {@code DROP TABLE … PURGE}, tout {@code DROP TABLE} d'un Trino dédié)
 *       part chez Polaris en {@code purgeRequested=false} ; si Polaris l'accepte, graal-api met la purge en file
 *       ({@link IcebergTablePurges}) et l'exécute lui-même, à débit plafonné, avec son propre client S3. Polaris
 *       refuse d'ailleurs toute purge (catalogue en {@code drop-with-purge=false}). La règle du locataire
 *       ({@value IcebergTablePurges#POLICY_KEY} = {@code admins}) refuse en 403 la purge demandée par un run dont
 *       l'identité n'administre pas le locataire, AVANT que rien ne parte chez Polaris.</li>
 * </ul>
 * <p>Comme les autres routes de {@code /iceberg/**}, il est INTERNE : une requête passée par un ingress reçoit
 * 404. En service, le {@code ForwardedHeaderTransformer} retire X-Forwarded-For et Forwarded avant les
 * filtres : c'est {@code X-Real-IP} (posé par l'ingress) qui décide. Filtre AVANT la chaîne de sécurité : le
 * jeton Polaris n'est pas un jeton de graal-api, c'est le relais qui le vérifie.</p>
 */
@Slf4j
public class IcebergPolarisRelay implements WebFilter, Ordered {

    static final Pattern PATH = Pattern.compile("^/iceberg/([A-Za-z0-9_-]+)/polaris/(v1/.*)$");
    /** {@code v1/<catalogue>/namespaces/<ns>/tables/<table>} (segments ENCODÉS) : la cible d'un DROP. */
    static final Pattern TABLE = Pattern.compile("^v1/[^/]+/namespaces/([^/]+)/tables/([^/]+)$");
    /** Le paramètre d'Iceberg REST qui demande la purge ; toute casse de valeur, toute place dans la requête. */
    static final Pattern PURGE_REQUESTED = Pattern.compile("(^|&)purgeRequested=([^&]*)");
    static final Set<HttpMethod> METHODS = Set.of(HttpMethod.GET, HttpMethod.HEAD, HttpMethod.POST, HttpMethod.DELETE);
    /** Vers Polaris : ce qu'un client Iceberg REST envoie. */
    static final List<String> REQUEST_HEADERS = List.of(HttpHeaders.AUTHORIZATION, HttpHeaders.CONTENT_TYPE, HttpHeaders.ACCEPT,
            HttpHeaders.CONTENT_ENCODING, "X-Iceberg-Access-Delegation", "X-Client-Version", "X-Client-Git-Commit-Short");
    /** Vers le run : le type, l'ETag (chargement conditionnel d'une table) et l'encodage. */
    static final List<String> RESPONSE_HEADERS = List.of(HttpHeaders.CONTENT_TYPE, HttpHeaders.ETAG, HttpHeaders.CONTENT_ENCODING);
    private static final Pattern FORBIDDEN_RAW = Pattern.compile("(?i)%2f|%2e|%5c|%25|\\\\|;");
    /** Le plus gros corps relayé (un commit de table : quelques Kio en pratique). */
    static final long MAX_BODY = 10L * 1024 * 1024;
    static final Duration EXCHANGE_TIMEOUT = Duration.ofMinutes(2);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final PolarisCatalog catalog;
    private final boolean enabled;
    private final WebClient client;
    /** ADR 0117 : la file des purges et ce qu'il faut pour juger l'identité d'un run ; {@code null} = aucune purge relayée. */
    private IcebergTablePurges purges;
    private RunTokenAuthenticator runTokens;
    private graal.systems.system.port.TenantManagerInputPort tenants;

    /** {@code enabled} : {@code graal.iceberg.polaris.run-relay} ; faux = 501, les runs joignent Polaris en direct. */
    public IcebergPolarisRelay(PolarisCatalog catalog, boolean enabled) {
        this(catalog, enabled, WebClient.builder().clientConnector(new ReactorClientHttpConnector(
                HttpClient.create(ConnectionProvider.builder("graal-polaris-relay")
                                .maxConnections(64)
                                .pendingAcquireMaxCount(256)
                                .pendingAcquireTimeout(Duration.ofSeconds(10))
                                .maxIdleTime(Duration.ofSeconds(30))
                                .build())
                        .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 5_000)
                        .followRedirect(false)
                        .responseTimeout(EXCHANGE_TIMEOUT))).build());
    }

    IcebergPolarisRelay(PolarisCatalog catalog, boolean enabled, WebClient client) {
        this.catalog = catalog;
        this.enabled = enabled;
        this.client = client;
    }

    /**
     * Arme le traitement des purges (ADR 0117). Sans lui, une purge part telle quelle et Polaris la refuse (403,
     * {@code drop-with-purge=false}).
     */
    public IcebergPolarisRelay withPurges(IcebergTablePurges purges, RunTokenAuthenticator runTokens,
                                          graal.systems.system.port.TenantManagerInputPort tenants) {
        this.purges = purges;
        this.runTokens = runTokens;
        this.tenants = tenants;
        return this;
    }

    @Override
    public int getOrder() {
        return -205;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        String path = exchange.getRequest().getPath().pathWithinApplication().value();
        Matcher m = PATH.matcher(path);
        if (!m.matches()) {
            return chain.filter(exchange);
        }
        HttpHeaders h = exchange.getRequest().getHeaders();
        if (h.containsHeader("X-Real-IP") || h.containsHeader("X-Forwarded-For") || h.containsHeader("Forwarded")
                || !exchange.getRequest().getPath().contextPath().value().isEmpty()) {
            return status(exchange, HttpStatus.NOT_FOUND);
        }
        if (!this.enabled || !this.catalog.enabled() || !this.catalog.settings().rest()) {
            return error(exchange, HttpStatus.NOT_IMPLEMENTED, "feature_disabled", "iceberg.polaris : relais servi en mode rest seulement");
        }
        HttpMethod method = exchange.getRequest().getMethod();
        if (!METHODS.contains(method)) {
            return error(exchange, HttpStatus.METHOD_NOT_ALLOWED, "MethodNotAllowed", "method not relayed");
        }
        // `tail` vient du chemin dans l'application, ENCODÉ : c'est lui, et lui seul, qui part chez Polaris.
        String tail = m.group(2);
        String query = exchange.getRequest().getURI().getRawQuery();
        if (!safe(tail) || FORBIDDEN_RAW.matcher(tail).find() || (query != null && query.contains("%25"))) {
            return error(exchange, HttpStatus.BAD_REQUEST, "BadRequestException", "path not relayed");
        }
        String tenantId = m.group(1);
        List<String> authorizations = h.getOrEmpty(HttpHeaders.AUTHORIZATION);
        String authorization = authorizations.size() == 1 ? authorizations.get(0) : null;
        Matcher table = HttpMethod.DELETE.equals(method) ? TABLE.matcher(tail) : null;
        boolean purge = table != null && table.matches() && purgeRequested(query) && this.purges != null;
        return runTokenOf(tenantId, authorization).flatMap(valid -> !valid
                ? error(exchange, HttpStatus.UNAUTHORIZED, "NotAuthorizedException", "a catalog token of a run of this tenant is required")
                : purge ? purge(exchange, h, path, tail, query, authorization, tenantId, table.group(1), table.group(2))
                : relay(exchange, method, h, path, tail, query, authorization, null));
    }

    /** {@code purgeRequested=true} (toute casse) parmi les paramètres de la requête. */
    static boolean purgeRequested(String query) {
        if (query == null) {
            return false;
        }
        Matcher m = PURGE_REQUESTED.matcher(query);
        while (m.find()) {
            if ("true".equalsIgnoreCase(m.group(2))) {
                return true;
            }
        }
        return false;
    }

    /** La même requête, chaque {@code purgeRequested} réécrit à {@code false} (ADR 0117 : Polaris ne purge jamais). */
    static String withoutPurge(String query) {
        return PURGE_REQUESTED.matcher(query).replaceAll("$1purgeRequested=false");
    }

    /**
     * Un DROP avec purge (ADR 0117) : la règle du locataire pour un run, la table relue (emplacement et métadonnées
     * courantes) sous le compte de graal-api, puis le DROP SANS purge chez Polaris sous le jeton du client (Polaris
     * juge le droit), et seulement s'il réussit, la purge en file.
     */
    private Mono<Void> purge(ServerWebExchange exchange, HttpHeaders h, String path, String tail, String query, String authorization,
                             String tenantId, String nsSegment, String tableSegment) {
        String namespace = org.springframework.web.util.UriUtils.decode(nsSegment, java.nio.charset.StandardCharsets.UTF_8);
        String table = org.springframework.web.util.UriUtils.decode(tableSegment, java.nio.charset.StandardCharsets.UTF_8);
        JWTClaimsSet c = this.catalog.issuer().verify(authorization.substring(7).trim(), Instant.now()).orElse(null);
        RunTokens.Claims run = c == null ? null : IcebergOidcEndpoints.claimsOf(c, tenantId);
        Mono<Boolean> allowed;
        String requestedBy;
        if (run != null) {
            requestedBy = "run " + run.jobId() + "/" + run.runId() + " (" + run.clientId() + ")";
            allowed = this.runTokens.authenticateClaims(run)
                    .flatMap(a -> this.tenants.findTenantById(tenantId)
                            .flatMap(tenant -> this.purges.mayPurge(tenant)
                                    .contextWrite(org.springframework.security.core.context.ReactiveSecurityContextHolder.withAuthentication(a))))
                    .defaultIfEmpty(false)
                    .onErrorResume(e -> {
                        log.warn("Relais Polaris : purge refusée, identité du run {} illisible ({})", run.runId(), e.toString());
                        return Mono.just(false);
                    });
        } else {
            // Le moteur d'un entrepôt dédié : graal-api compose son DROP (sortie `replace`), droit du lanceur vérifié.
            requestedBy = "engine " + engineOf(c);
            allowed = Mono.just(true);
        }
        String rewritten = withoutPurge(query);
        return allowed.flatMap(ok -> !ok
                ? error(exchange, HttpStatus.FORBIDDEN, "ForbiddenException", "DROP TABLE ... PURGE is reserved to the administrators of"
                        + " this tenant (" + IcebergTablePurges.POLICY_KEY + "=admins); a DROP without PURGE is allowed")
                : this.purges.locate(tenantId, namespace, table)
                        .onErrorResume(e -> {
                            log.warn("Relais Polaris : table {}.{} illisible avant sa purge ({}), DROP relayé sans purge", namespace, table,
                                    e.toString());
                            return Mono.just(java.util.Optional.empty());
                        })
                        .flatMap(target -> relay(exchange, HttpMethod.DELETE, h, path, tail, rewritten, authorization,
                                target.isEmpty() ? null : Mono.defer(() -> this.purges.enqueue(tenantId, target.get(), requestedBy))
                                        .onErrorResume(e -> {
                                            log.error("Relais Polaris : {} SUPPRIMÉE mais sa purge n'a pas pu être mise en file — "
                                                    + "fichiers orphelins sous {} ({})", target.get().display(), target.get().location(), e.toString());
                                            return Mono.empty();
                                        }).then())));
    }

    private static String engineOf(JWTClaimsSet c) {
        try {
            return c == null ? "?" : String.valueOf(c.getStringClaim("graal_engine"));
        } catch (java.text.ParseException e) {
            return "?";
        }
    }

    /** {@code afterSuccess} : joué si Polaris répond 2xx, AVANT d'écrire la réponse (la purge en file). */
    private Mono<Void> relay(ServerWebExchange exchange, HttpMethod method, HttpHeaders h, String path, String tail,
                             String query, String authorization, Mono<Void> afterSuccess) {
        if (HttpMethod.POST.equals(method) && (h.getContentLength() < 0 || h.getContentLength() > MAX_BODY)) {
            return h.getContentLength() < 0
                    ? error(exchange, HttpStatus.LENGTH_REQUIRED, "BadRequestException", "Content-Length required")
                    : error(exchange, HttpStatus.CONTENT_TOO_LARGE, "BadRequestException", "body too large");
        }
        URI target = URI.create(this.catalog.settings().catalogUri() + "/" + tail + (query == null ? "" : "?" + query));
        WebClient.RequestBodySpec spec = this.client.method(method).uri(target);
        spec.headers(out -> {
            REQUEST_HEADERS.forEach(name -> {
                List<String> values = h.get(name);
                if (values != null) {
                    out.put(name, values);
                }
            });
            out.set(HttpHeaders.AUTHORIZATION, authorization);
        });
        WebClient.RequestHeadersSpec<?> request = HttpMethod.POST.equals(method)
                ? spec.body((outputMessage, context) -> outputMessage.writeWith(exchange.getRequest().getBody()))
                : spec;
        return request.exchangeToMono(upstream -> {
                    Mono<Void> before = afterSuccess != null && upstream.statusCode().is2xxSuccessful() ? afterSuccess : Mono.empty();
                    return before.then(Mono.defer(() -> write(exchange, upstream)));
                })
                .timeout(EXCHANGE_TIMEOUT)
                .onErrorResume(e -> {
                    log.warn("Relais Polaris : {} {} en échec ({})", method, path, e.toString());
                    return exchange.getResponse().isCommitted() ? Mono.error(e)
                            : error(exchange, HttpStatus.SERVICE_UNAVAILABLE, "ServiceUnavailableException", "iceberg.polaris unreachable");
                });
    }

    private static Mono<Void> write(ServerWebExchange exchange, org.springframework.web.reactive.function.client.ClientResponse upstream) {
        ServerHttpResponse response = exchange.getResponse();
        response.setStatusCode(upstream.statusCode());
        HttpHeaders in = upstream.headers().asHttpHeaders();
        RESPONSE_HEADERS.forEach(name -> {
            List<String> values = in.get(name);
            if (values != null) {
                response.getHeaders().put(name, values);
            }
        });
        response.getHeaders().setCacheControl("no-store");
        return response.writeWith(upstream.bodyToFlux(DataBuffer.class));
    }

    /**
     * Un jeton de graal-api, valide, pour un run de {@code tenantId} ; ou un jeton de MOTEUR dont l'entrepôt EXISTE encore
     * (revue ADR 0113, point 5 : un jeton émis avant la suppression de l'entrepôt ne survit pas à la suppression).
     */
    Mono<Boolean> runTokenOf(String tenantId, String authorization) {
        IcebergOidcIssuer issuer = this.catalog.issuer();
        if (issuer == null || authorization == null || !authorization.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return Mono.just(false);
        }
        JWTClaimsSet c = issuer.verify(authorization.substring(7).trim(), Instant.now()).orElse(null);
        if (c == null) {
            return Mono.just(false);
        }
        if (IcebergOidcEndpoints.claimsOf(c, tenantId) != null) {
            return Mono.just(true);
        }
        if (IcebergOidcEndpoints.engineClaims(c, tenantId)) {
            try {
                Long generation = c.getLongClaim("graal_gen");
                return this.catalog.engineExists(tenantId, c.getStringClaim("graal_engine"),
                        generation == null ? null : Integer.valueOf(generation.intValue()));
            } catch (java.text.ParseException e) {
                return Mono.just(false);
            }
        }
        return Mono.just(false);
    }

    /** Aucun segment vide, {@code .} ni {@code ..}, ni anti-barre (chemin ENCODÉ : les formes encodées sont refusées à part). */
    static boolean safe(String tail) {
        for (String segment : tail.split("/", -1)) {
            if (".".equals(segment) || "..".equals(segment) || segment.contains("\\")) {
                return false;
            }
        }
        return !tail.contains("//");
    }

    /** L'erreur au format Iceberg REST ({@code {"error": {message, type, code}}}). */
    private static Mono<Void> error(ServerWebExchange exchange, HttpStatus status, String type, String message) {
        exchange.getResponse().setStatusCode(status);
        exchange.getResponse().getHeaders().setContentType(MediaType.APPLICATION_JSON);
        byte[] body = JSON.writeValueAsBytes(Map.of("error", Map.of("message", message, "type", type, "code", status.value())));
        return exchange.getResponse().writeWith(Mono.just(exchange.getResponse().bufferFactory().wrap(body)));
    }

    private static Mono<Void> status(ServerWebExchange exchange, HttpStatus status) {
        exchange.getResponse().setStatusCode(status);
        return exchange.getResponse().setComplete();
    }
}
