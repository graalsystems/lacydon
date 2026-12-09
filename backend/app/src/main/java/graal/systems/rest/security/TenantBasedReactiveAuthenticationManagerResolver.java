package graal.systems.rest.security;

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
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.nimbusds.jwt.SignedJWT;
import graal.systems.core.*;
import graal.systems.rest.TenantUtils;
import io.netty.channel.ChannelOption;
import io.netty.handler.timeout.ReadTimeoutHandler;
import io.netty.handler.timeout.WriteTimeoutHandler;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.security.authentication.ReactiveAuthenticationManager;
import org.springframework.security.authentication.ReactiveAuthenticationManagerResolver;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.server.resource.authentication.BearerTokenAuthenticationToken;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationProvider;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.server.ServerWebExchange;
import reactor.cache.CacheMono;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Signal;
import reactor.netty.http.client.HttpClient;
import reactor.util.function.Tuple2;
import reactor.util.function.Tuples;

import jakarta.annotation.PostConstruct;
import java.text.ParseException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

// https://docs.spring.io/spring-security/site/docs/5.2.1.RELEASE/reference/htmlsingle/#resolving-the-tenant-by-request-material
@Slf4j
public class TenantBasedReactiveAuthenticationManagerResolver implements ReactiveAuthenticationManagerResolver<ServerWebExchange> {

    private Cache<String, TenantReactiveAuthenticationManager> cache = CacheBuilder.newBuilder().build();

    private final Function<ServerWebExchange, Mono<Boolean>> isPublic;

    private final Function<String, Mono<Tenant>> idToTenant;

    private final Function<Tuple2<Tenant, String>, Mono<User>> externalUserIdToUser;
    private final Function<Tuple2<Tenant, String>, Mono<User>> userIdToUser;

    @Value("${keycloak.auth-endpoint}")
    private String authUrl;

    /**
     * Origine a joindre pour les appels de SERVEUR A SERVEUR. Meme distinction que
     * {@link #jwksEndpoint} : {@link #authUrl} <strong>identifie</strong> l'emetteur (elle est
     * publique, elle sert de reference au {@code iss}), celle-ci dit par ou le processus
     * <strong>joint</strong> Keycloak. Vide cote configuration ⇒ l'URL publique, donc le
     * comportement d'avant.
     *
     * <p>Le seul usage ici est l'echange {@code /realms/<realm>/broker/admin/token}, fait a
     * CHAQUE requete d'un administrateur plateforme federe. Il passait par l'ingress public.</p>
     */
    @Value("${keycloak.backchannel-endpoint}")
    @Setter
    private String backchannelUrl;

    /**
     * Client OIDC de la console. C'est LUI qui distingue un jeton d'utilisateur d'un jeton
     * machine : {@code azp == uiClientId} ⇒ {@code AuthenticationType.USER}.
     *
     * <p>La valeur etait ecrite en dur, {@code "graal-ui"}, alors que la meme notion existe en
     * configuration sous {@code keycloak.ui-client-id} — et que c'est ELLE que le provisionnement
     * utilise pour nommer le client qu'il cree dans chaque realm tenant
     * ({@code KeycloakTenantIdentityAdapter}). Les deux ne pouvaient donc diverger qu'en silence :
     * renommer le client par la configuration aurait fait passer TOUS les utilisateurs pour des
     * machines. Symptome : {@code MISSING_OWNER} a chaque creation, et des droits evalues comme
     * ceux d'un client. Aucun message n'aurait pointe la cause.</p>
     */
    @Value("${keycloak.ui-client-id:graal-ui}")
    @Setter
    private String uiClientId;

    /**
     * Client PUBLIC de la CLI (lot KG2b, ADR 0114 addendum : device flow seul, posé dans chaque realm de locataire). Son
     * jeton est celui d'un UTILISATEUR, mais SEULEMENT sous {@value #CLI_PATH} (routes {@code me/*} du KDC géré) : partout
     * ailleurs il reste un jeton CLIENT, sans affectation donc sans droit — un code d'appareil approuvé par erreur
     * (hameçonnage du device flow) ne donne que ce que ces routes donnent. Vide : aucun client de CLI reconnu.
     */
    @Value("${keycloak.cli-client-id:graal-cli}")
    @Setter
    private String cliClientId;

    /** Le seul préfixe où un jeton de la CLI est celui d'un utilisateur. */
    public static final String CLI_PATH = "/api/v1/kerberos/kdc/me/";

    /** Sur le chemin BRUT, mêmes refus que la façade Iceberg : segment {@code .}/{@code ..}, barre double, caractère encodé. */
    public static boolean isCliPath(ServerWebExchange exchange) {
        String raw = exchange.getRequest().getURI().getRawPath();
        String path = exchange.getRequest().getPath().pathWithinApplication().value();
        return raw != null && raw.equals(path) && raw.matches("^/api/v1/kerberos/kdc/me/(client-config|certificate)$");
    }

    @Value("${keycloak.issuers}")
    private List<String> issuers;

    /**
     * Origine a interroger pour TELECHARGER les cles publiques (JWKS). Vide ⇒ on utilise
     * {@code keycloak.auth-endpoint}, c'est-a-dire l'URL publique.
     *
     * <h2>Pourquoi cette distinction</h2>
     * <p>Deux choses differentes portent le meme nom dans la configuration d'un OIDC : l'URL qui
     * <strong>identifie</strong> l'emetteur ({@code iss}, figee par {@code KC_HOSTNAME}, publique,
     * validee par {@link JwtMultiIssuersValidator}) et l'URL par laquelle le service
     * <strong>joint</strong> Keycloak pour recuperer ses cles. En cluster, la seconde est un nom
     * de service interne : le pod n'a aucune raison de sortir par l'ingress, de repasser par TLS
     * public et par le DNS externe pour lire un document public de sa propre plateforme.</p>
     *
     * <p>Quand elle est renseignee, on construit le decodeur avec
     * {@code NimbusJwtDecoder.withJwkSetUri(...)} au lieu de {@code JwtDecoders.fromIssuerLocation(...)} :
     * on saute la decouverte {@code /.well-known/openid-configuration}, dont le seul apport etait
     * de verifier que l'emetteur annonce correspond — verification que
     * {@link JwtMultiIssuersValidator} fait deja, et contre la liste des origines
     * <strong>autorisees</strong>, ce qui est plus fort. Le chemin des cles,
     * {@code /realms/<realm>/protocol/openid-connect/certs}, est stable depuis Keycloak 12 et
     * inchange en 26.</p>
     */
    @Value("${keycloak.jwks-endpoint:}")
    @Setter
    private String jwksEndpoint;

    @Setter
    private boolean useTenantClaim = false;

    private Function<Authentication, Mono<Authentication>> customAuthenticationProvider;

    /**
     * Authentification d'un jeton de run de la façade REST Iceberg (ADR 0029) : (locataire du chemin,
     * jeton) → authentification de l'identité du job. {@code null} ⇒ un jeton de run est refusé.
     */
    @Setter
    private java.util.function.BiFunction<String, String, Mono<Authentication>> runTokenAuthentication;

    /** Préfixe d'un jeton de run ({@code RunTokens.PREFIX}). */
    public static final String RUN_TOKEN_PREFIX = "grt1.";

    /**
     * L'authentification d'une clé de projet de la passerelle LLM ({@code gk1.…}, ADR 0080) : locataire,
     * clé → authentification. Posée par la chaîne de sécurité si le contexte {@code ai} est monté ; sans
     * elle, toute clé est refusée.
     */
    @Setter
    private java.util.function.BiFunction<String, String, Mono<Authentication>> llmKeyAuthentication;

    /** Préfixe d'une clé de projet de la passerelle LLM ({@code LlmKeys.PREFIX}). */
    public static final String LLM_KEY_PREFIX = "gk1.";

    /** Le seul préfixe sous lequel une clé de passerelle est acceptée : l'API compatible OpenAI. */
    public static final String LLM_KEY_PATH = "/api/v1/llm/v1/";

    /**
     * Une clé de passerelle n'est lue que sous {@value #LLM_KEY_PATH}, sur le chemin BRUT : un segment
     * {@code .}/{@code ..}, une barre double ou un caractère encodé la refusent (même règle que la façade
     * Iceberg, revue du 2026-10-02, point 9).
     */
    public static boolean isLlmKeyPath(ServerWebExchange exchange) {
        String raw = exchange.getRequest().getURI().getRawPath();
        String path = exchange.getRequest().getPath().pathWithinApplication().value();
        if (raw == null || !raw.equals(path) || !raw.startsWith(LLM_KEY_PATH) || raw.contains("//") || raw.contains("%")) {
            return false;
        }
        for (String segment : raw.split("/")) {
            if (segment.equals(".") || segment.equals("..")) {
                return false;
            }
        }
        return raw.matches("^/api/v1/llm/v1/[A-Za-z0-9/_-]+$");
    }

    /**
     * Les routes de la façade Iceberg, sur le chemin BRUT (encodé) de la requête : {@code /iceberg/<locataire>/v1/...}.
     * Un segment {@code .}/{@code ..}, une barre double, un {@code ;} (paramètre de matrice) ou un
     * caractère encodé ({@code %2e}, {@code %2f}, {@code %69}…) ailleurs que dans le nom de table est
     * refusé : un chemin qui commence par {@code /iceberg/} sans être routé vers la façade ne doit
     * jamais recevoir l'authentification d'un jeton de run (revue du 2026-10-02, point 9).
     */
    private static final java.util.regex.Pattern RUN_TOKEN_PATH =
            java.util.regex.Pattern.compile("^/iceberg/[A-Za-z0-9_-]+/v1/[A-Za-z0-9_./$%-]*$");

    /**
     * Les routes du proxy MLflow qu'un run appelle avec son jeton (ADR 0042 §2) :
     * {@code /mlflow/<locataire>/<projet>/api/2.0/mlflow/...} et {@code .../api/2.0/mlflow-artifacts/...}.
     * Mêmes refus que pour la façade Iceberg. JAMAIS {@code /mlflow/<locataire>/<projet>/run-token} :
     * un jeton de run n'en émet pas d'autre.
     */
    private static final java.util.regex.Pattern MLFLOW_RUN_TOKEN_PATH =
            java.util.regex.Pattern.compile("^/mlflow/[A-Za-z0-9_-]+/[A-Za-z0-9_-]+/api/2\\.0/mlflow(-artifacts)?/[A-Za-z0-9_./$%-]*$");

    /** Les seuls endroits où un jeton de run est accepté : la façade REST Iceberg et le proxy MLflow. */
    public static boolean isRunTokenPath(ServerWebExchange exchange) {
        String raw = exchange.getRequest().getURI().getRawPath();
        String path = exchange.getRequest().getPath().pathWithinApplication().value();
        if (raw == null || !raw.equals(path)) {
            return false;
        }
        String head;
        if (RUN_TOKEN_PATH.matcher(raw).matches()) {
            head = raw.substring(0, raw.indexOf("/v1/") + 4);
        } else if (MLFLOW_RUN_TOKEN_PATH.matcher(raw).matches()) {
            // Le proxy MLflow est AUSSI servi par l'ingress (le client mlflow des utilisateurs) ; un jeton
            // de run, lui, n'y est accepté que depuis l'intérieur du cluster, comme sur la façade Iceberg
            // (qui n'est pas servie par l'ingress du tout) : un jeton sorti d'un run ne sert pas d'Internet.
            var headers = exchange.getRequest().getHeaders();
            if (headers.containsHeader("X-Real-IP") || headers.containsHeader("X-Forwarded-For") || headers.containsHeader("Forwarded")) {
                return false;
            }
            head = raw.substring(0, raw.indexOf("/api/2.0/") + 9);
        } else {
            return false;
        }
        for (String segment : raw.split("/")) {
            if (segment.equals(".") || segment.equals("..")) {
                return false;
            }
        }
        return !raw.contains("//") && !head.contains("%") && !raw.toLowerCase(java.util.Locale.ROOT).matches(".*%(2e|2f|5c|3b|00|25).*");
    }

    public WebClient webClient;

    @PostConstruct
    public void init() {
        this.webClient = buildWebClient();
    }

    public WebClient buildWebClient() {
        HttpClient httpClient = HttpClient.create()
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 20000)
                .responseTimeout(Duration.ofMillis(20000))
                .doOnConnected(conn ->
                        conn.addHandlerLast(new ReadTimeoutHandler(20000, TimeUnit.MILLISECONDS))
                                .addHandlerLast(new WriteTimeoutHandler(20000, TimeUnit.MILLISECONDS)))
                .httpResponseDecoder(spec -> spec.maxHeaderSize(32 * 1024)) // 32kb for headers
                .followRedirect(true);

        return WebClient.builder()
                .clientConnector(new ReactorClientHttpConnector(httpClient))
                .build();
    }

    public TenantBasedReactiveAuthenticationManagerResolver(
            Function<String, Mono<Tenant>> idToTenant,
            Function<Tuple2<Tenant, String>, Mono<User>> externalUserIdToUser,
            Function<Tuple2<Tenant, String>, Mono<User>> userIdToUser,
            Function<ServerWebExchange, Mono<Boolean>> isPublic,
            Function<Authentication, Mono<Authentication>> customAuthenticationProvider
    ) {
        this.idToTenant = idToTenant;
        this.externalUserIdToUser = externalUserIdToUser;
        this.userIdToUser = userIdToUser;
        this.isPublic = isPublic;
        this.customAuthenticationProvider = customAuthenticationProvider;
    }

    @Override
    public Mono<ReactiveAuthenticationManager> resolve(ServerWebExchange exchange) {
        return resolveRaw(exchange)
                // AuthenticationWebFilter leve `IllegalStateException: No provider found for ...` (500)
                // quand le resolveur OU le gestionnaire se terminent VIDES. Aucun des deux ne doit le
                // faire : un vide devient un refus (401). Mesure : prod, 2026-11-01 19:36:59Z.
                .switchIfEmpty(Mono.defer(() -> Mono.error(new BadCredentialsException("Aucun gestionnaire d'authentification"))))
                .map(manager -> authentication -> manager.authenticate(authentication)
                        .switchIfEmpty(Mono.defer(() -> {
                            log.warn("Authentification terminee sans resultat : refusee (401)");
                            return Mono.error(new BadCredentialsException("Authentification impossible"));
                        })));
    }

    /** Le locataire, ou un refus 401 qui nomme la cause dans le journal (jamais le jeton). */
    private Mono<Tenant> tenantOrDeny(String tenantId, String lookup) {
        return this.idToTenant.apply(tenantId)
                .switchIfEmpty(Mono.defer(() -> {
                    log.warn("Locataire {} introuvable ({}) : authentification refusee", tenantId, lookup);
                    return Mono.error(new BadCredentialsException("Locataire inconnu"));
                }));
    }

    private Mono<ReactiveAuthenticationManager> resolveRaw(ServerWebExchange exchange) {
        // Bypass auth?
        if (this.isPublic != null) {
            return this.isPublic.apply(exchange)
                    .flatMap(r -> {
                        if (r) {
                            return Mono.just(authentication -> Mono.just(authentication));
                        } else {
                            return prepareManager(exchange);
                        }
                    });
        }
        return prepareManager(exchange);
    }

    private Mono<ReactiveAuthenticationManager> prepareManager(ServerWebExchange exchange) {
        String tenantId;
        if (this.useTenantClaim) {
            try {
                SignedJWT parse = SignedJWT.parse(exchange.getRequest().getHeaders().getFirst(HttpHeaders.AUTHORIZATION).replace("Bearer ", ""));
                tenantId = parse.getJWTClaimsSet().getStringClaim("tenant");
            } catch (ParseException e) {
                log.warn("Can not extract issuer from token");
                return Mono.error(SharedErrorCodes.UNKNOWN.wrapAsException());
            }
        } else {
            // Spring Framework 7 : HttpHeaders n'implemente plus MultiValueMap,
            // containsKey(Object) a disparu au profit de containsHeader(String).
            if (!exchange.getRequest().getHeaders().containsHeader(TenantUtils.X_TENANT_ID)) {
                log.info("Missing tenant header");
                return Mono.error(SharedErrorCodes.UNKNOWN.wrapAsException());
            }
            tenantId = exchange.getRequest().getHeaders().get(TenantUtils.X_TENANT_ID).get(0);
        }
        String authorization = exchange.getRequest().getHeaders().getFirst(HttpHeaders.AUTHORIZATION);
        if (authorization == null) {
            log.warn("Requete authentifiee sans en-tete Authorization (locataire {}) : refusee", tenantId);
            return Mono.error(new BadCredentialsException("En-tete Authorization absent"));
        }
        if (authorization.startsWith("Bearer " + RUN_TOKEN_PREFIX)) {
            if (this.runTokenAuthentication == null || !isRunTokenPath(exchange)) {
                return Mono.just(authentication -> Mono.error(new BadCredentialsException("Jeton de run refuse ici")));
            }
            String tenant = tenantId;
            return Mono.just(authentication -> authentication instanceof BearerTokenAuthenticationToken bearer
                    ? this.runTokenAuthentication.apply(tenant, bearer.getToken())
                    : Mono.error(new BadCredentialsException("Jeton de run attendu")));
        }
        if (authorization.startsWith("Bearer " + LLM_KEY_PREFIX)) {
            if (this.llmKeyAuthentication == null || !isLlmKeyPath(exchange)) {
                return Mono.just(authentication -> Mono.error(new BadCredentialsException("Clé de passerelle refusée ici")));
            }
            String tenant = tenantId;
            return Mono.just(authentication -> authentication instanceof BearerTokenAuthenticationToken bearer
                    ? this.llmKeyAuthentication.apply(tenant, bearer.getToken())
                    : Mono.error(new BadCredentialsException("Clé de passerelle attendue")));
        }
        if (authorization.startsWith("GRAAL-HMAC-SHA256") && this.customAuthenticationProvider != null) {
            return tenantOrDeny(tenantId, "HMAC").map(tenant -> new ConfigurableTenantReactiveAuthenticationManager(tenant, this.customAuthenticationProvider));
        } else {
            return doIt(tenantId, isCliPath(exchange));
        }
    }

    /**
     * Le gestionnaire d'authentification du locataire, depuis le cache <strong>quand le realm n'a
     * pas change</strong>.
     *
     * <h2>Le defaut corrige le 2026-09-26</h2>
     * <p>Le cache etait un {@code CacheBuilder.newBuilder().build()} — <strong>sans expiration et
     * sans invalidation</strong> — et la valeur mise dedans porte un {@code JwtDecoder} lie au NOM
     * DU REALM. Un locataire supprime puis recree (nouveau realm, meme identifiant) continuait donc
     * d'etre authentifie contre le realm <strong>disparu</strong>, et pour toute la duree de vie du
     * processus :</p>
     * <pre>
     *   500 AuthenticationServiceException: An error occurred while attempting to decode the Jwt:
     *   404 Not Found on GET "…/realms/energie-demo-6b9c7ae6…/protocol/openid-connect/certs":
     *   {"error":"Realm does not exist"}
     * </pre>
     * <p>Mesure du 2026-09-26 : apres un {@code seed.py --reset --reset-locataire} suivi d'un
     * re-seed, <strong>neuf etapes sur douze</strong> tombaient en 500 — sur un locataire pourtant
     * cree deux secondes plus tot. Le seul remede etait de redemarrer {@code graal-api}.</p>
     *
     * <p>C'est le pendant exact du defaut de cache deja corrige dans {@code TenantManager} (un
     * locataire supprime restait authentifie 60 minutes) : le correctif d'alors invalidait le cache
     * du registre, pas celui-ci. On ne fait donc plus confiance a la cle seule — on resout le
     * locataire (lecture en memoire : {@code TenantManager} a son propre cache et les ponts de
     * {@code TenantRegistryBridges} ne sortent plus en HTTP) et on <strong>compare le realm</strong>.
     * Une entree dont le realm ne correspond plus est remplacee, pas reutilisee.</p>
     */
    private TenantReactiveAuthenticationManager managerFor(String tenantId, Tenant tenant) {
        TenantReactiveAuthenticationManager cached = this.cache.getIfPresent(tenantId);
        if (cached != null && cached.getTenant() != null
                && Objects.equals(cached.getTenant().getRealm(), tenant.getRealm())) {
            return cached;
        }
        if (cached != null) {
            log.info("Le realm du locataire {} a change ({} -> {}) : le gestionnaire d'authentification est reconstruit",
                    tenantId, cached.getTenant() == null ? null : cached.getTenant().getRealm(), tenant.getRealm());
        }
        // Check the token against the realm of the tenant or the admin tenant, depending of the issuer in the token
        JwtDecoder compositeJwtDecoder = new CompositeJwtDecoder(getNimbusJwtDecoder(SharedConstants.ADMIN_REALM), getNimbusJwtDecoder(tenant.getRealm()));
        JwtAuthenticationProvider jwtAuthenticationProvider = new JwtAuthenticationProvider(compositeJwtDecoder); // Try to download the /.well-known/openid-configuration and look for jwks_uri
        TenantReactiveAuthenticationManager manager = new TenantReactiveAuthenticationManager(tenant, jwtAuthenticationProvider);
        this.cache.put(tenantId, manager);
        return manager;
    }

    /**
     * USER si et seulement si le jeton vient du client de la console ({@code azp} = client UI) ;
     * tout autre jeton — y compris une Application qui porte encore la revendication {@code user}
     * — est un CLIENT (R2.1).
     */
    static AuthenticationType authenticationTypeOf(Jwt jwt, String uiClientId) {
        return authenticationTypeOf(jwt, uiClientId, null);
    }

    /**
     * {@code cliClientId} non nul : la requête vise une route {@code me/*} du KDC géré, où le client de la CLI vaut celui de
     * la console ({@link #isCliPath}).
     */
    static AuthenticationType authenticationTypeOf(Jwt jwt, String uiClientId, String cliClientId) {
        // `equals`, pas `equalsIgnoreCase` (revue du 2026-09-29) : un clientId Keycloak est sensible
        // a la casse ; un client `GRAAL-UI` cree dans un realm de locataire serait sinon un USER.
        String azp = jwt.getClaimAsString("azp");
        return (uiClientId != null && uiClientId.equals(azp)) || (cliClientId != null && !cliClientId.isBlank() && cliClientId.equals(azp))
                ? AuthenticationType.USER : AuthenticationType.CLIENT;
    }

    public Mono<ReactiveAuthenticationManager> doIt(String tenantId) {
        return doIt(tenantId, false);
    }

    public Mono<ReactiveAuthenticationManager> doIt(String tenantId, boolean cliPath) {
        String cli = cliPath ? this.cliClientId : null;
        Mono<TenantReactiveAuthenticationManager> reactiveAuthenticationManagerMono =
                tenantOrDeny(tenantId, "jeton").map(tenant -> managerFor(tenantId, tenant));

        if (this.externalUserIdToUser != null) {
            return reactiveAuthenticationManagerMono
                    .map(authenticationManager ->
                            authentication -> authenticationManager.authenticate(authentication)
                                    .flatMap(a -> {
                                        Jwt jwt = (Jwt) a.getPrincipal();
                                        // Lot KG2b, revue sécurité du 2026-11-09 : hors des routes me/*, un jeton de la CLI
                                        // est REFUSÉ (401), pas rabattu en CLIENT — une affectation au client « graal-cli »
                                        // vaudrait sinon pour tous les jetons de la CLI du realm, hameçonnés compris.
                                        if (!cliPath && this.cliClientId != null && !this.cliClientId.isBlank()
                                                && this.cliClientId.equals(jwt.getClaimAsString("azp"))) {
                                            log.warn("Locataire {} : jeton de la CLI hors des routes /kerberos/kdc/me/* : refusé", tenantId);
                                            return Mono.error(new BadCredentialsException("Jeton de la CLI refusé ici"));
                                        }
                                        // R2.1 (revue du 2026-09-28) : la revendication `user` ne fait
                                        // plus d'un jeton client un utilisateur. Une Application graal
                                        // (client_credentials) portait un mappeur qui figeait `user` sur
                                        // son CREATEUR, et heritait ainsi de tous ses droits. Elle est
                                        // desormais un jeton CLIENT, verifie sous ses propres
                                        // affectations (`client`, azp) : sans affectation, aucun droit.
                                        AuthenticationType authenticationType = authenticationTypeOf(jwt, this.uiClientId, cli);
                                        String subject = jwt.getSubject();
                                        String applicationUser = null;

                                        if (!authenticationType.equals(AuthenticationType.USER)) {
                                            return Mono.just(new InternalAuthentication(tenantId, authenticationType, null, jwt, null, false, null));
                                        }

                                        if (PlatformAdminHint.isCandidate(jwt)) {
                                            // Check if auth for a user from admin realm via the configured admin identity provider
                                            return this.webClient
                                                    .get()
                                                    .uri(this.backchannelUrl + "/realms/" + authenticationManager.getTenant().getRealm()
                                                            + "/broker/" + SharedConstants.ADMIN_IDP_ALIAS + "/token")
                                                    .header("Authorization", "Bearer " + jwt.getTokenValue())
                                                    .accept(MediaType.APPLICATION_JSON)
                                                    .exchangeToMono(response -> {
                                                        if (response.statusCode().equals(HttpStatus.OK)) {
                                                            return response.bodyToMono(JsonNode.class)
                                                                    .flatMap(json -> {
                                                                        try {
                                                                            SignedJWT parse = SignedJWT.parse(json.get("access_token").asText());
                                                                            if (parse.getJWTClaimsSet().getStringClaim(JwtClaimNames.ISS).endsWith("/realms/" + SharedConstants.ADMIN_REALM)) {
                                                                                // For admin identity provider
                                                                                return getInternalAuthenticationForAdmin(parse.getJWTClaimsSet().getSubject(), tenantId, authenticationType, jwt);
                                                                            }
                                                                            return getInternalAuthenticationForUser(authenticationManager, applicationUser, tenantId, authenticationType, jwt, subject);
                                                                        } catch (ParseException e) {
                                                                            return Mono.error(e);
                                                                        }
                                                                    });
                                                        } else {
                                                            return getInternalAuthenticationForUser(authenticationManager, applicationUser, tenantId, authenticationType, jwt, subject);
                                                        }
                                                    });
                                        } else if (jwt.getClaimAsString(JwtClaimNames.ISS).endsWith("/realms/" + SharedConstants.ADMIN_REALM)) {
                                            return getInternalAuthenticationForAdmin(subject, tenantId, authenticationType, jwt);
                                        } else {
                                            return getInternalAuthenticationForUser(authenticationManager, applicationUser, tenantId, authenticationType, jwt, subject);
                                        }
                                    }));
        }
        return reactiveAuthenticationManagerMono.map(authenticationManager ->
                authentication -> authenticationManager.authenticate(authentication));
    }

    Mono<InternalAuthentication> getInternalAuthenticationForAdmin(String subject, String tenantId, AuthenticationType authenticationType, Jwt jwt) {
        return tenantOrDeny(SharedConstants.ADMIN_TENANT, "locataire plateforme")
                .flatMap(t -> this.externalUserIdToUser.apply(Tuples.of(t, subject))
                        .switchIfEmpty(Mono.defer(() -> userNotFound(tenantId, "utilisateur plateforme (remote id)"))))
                .map(u -> new InternalAuthentication(tenantId, authenticationType, u, jwt, null, true, null));
    }

    Mono<InternalAuthentication> getInternalAuthenticationForUser(TenantReactiveAuthenticationManager authenticationManager, String applicationUser, String tenantId, AuthenticationType authenticationType, Jwt jwt, String subject) {
        if (applicationUser != null) {
            return this.userIdToUser.apply(Tuples.of(authenticationManager.getTenant(), applicationUser))
                    .switchIfEmpty(Mono.defer(() -> userNotFound(tenantId, "utilisateur (id interne)")))
                    .map(u -> new InternalAuthentication(tenantId, authenticationType, u, jwt, null, false, null));

        } else {
            return this.externalUserIdToUser.apply(Tuples.of(authenticationManager.getTenant(), subject))
                    .switchIfEmpty(Mono.defer(() -> userNotFound(tenantId, "utilisateur (remote id)")))
                    .map(u -> new InternalAuthentication(tenantId, authenticationType, u, jwt, null, false, null));

        }
    }


    private static <T> Mono<T> userNotFound(String tenantId, String lookup) {
        log.warn("Locataire {} : {} introuvable : authentification refusee", tenantId, lookup);
        return Mono.error(new BadCredentialsException("Utilisateur inconnu"));
    }

    /**
     * Ou telecharger les cles publiques du realm. Rendue visible pour le test : c'est une decision
     * de configuration, pas un detail d'implementation.
     */
    String jwkSetUri(String realm) {
        String origin = (this.jwksEndpoint == null || this.jwksEndpoint.isBlank())
                ? this.authUrl
                : this.jwksEndpoint;
        return trimTrailingSlash(origin) + "/realms/" + realm + "/protocol/openid-connect/certs";
    }

    private static String trimTrailingSlash(String url) {
        String value = url == null ? "" : url.trim();
        while (value.endsWith("/")) {
            value = value.substring(0, value.length() - 1);
        }
        return value;
    }

    private NimbusJwtDecoder getNimbusJwtDecoder(String realm) {
        NimbusJwtDecoder jwtDecoder;
        if (this.jwksEndpoint == null || this.jwksEndpoint.isBlank()) {
            jwtDecoder = JwtDecoders.fromIssuerLocation(this.authUrl + "/realms/" + realm);
        } else {
            log.debug("Fetching JWKS of realm {} from the internal endpoint", realm);
            jwtDecoder = NimbusJwtDecoder.withJwkSetUri(jwkSetUri(realm)).build();
        }
        List<OAuth2TokenValidator<Jwt>> validators = new ArrayList<>();
        validators.add(new JwtTimestampValidator());
        // The issuer may have multiple accesspoint (internal or external)
        validators.add(new JwtMultiIssuersValidator(
                        this.issuers.stream().map(issuer -> issuer + "/realms/" + realm).toList()
                )
        );
        jwtDecoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(validators));
        return jwtDecoder;
    }
}
