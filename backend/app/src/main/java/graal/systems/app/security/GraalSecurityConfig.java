package graal.systems.app.security;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.springframework.security.authorization.AuthorizationDecision;
import graal.systems.system.api.workspace.WorkspaceProxyFilter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.web.server.util.matcher.ServerWebExchangeMatcher;
import org.springframework.beans.factory.annotation.Value;
import graal.systems.core.WorkspaceHosts;
import graal.systems.system.adapter.UserRepositoryAdapter;
import graal.systems.rest.TenantUtils;
import graal.systems.rest.security.TenantBasedReactiveAuthenticationManagerResolver;
import graal.systems.ai.domain.LlmKeyAuthenticator;
import graal.systems.system.iceberg.RunTokenAuthenticator;
import graal.systems.system.iceberg.RunTokens;
import graal.systems.system.port.TenantManagerInputPort;
import org.springframework.beans.factory.ObjectProvider;
import graal.systems.core.SignatureAuthenticationToken;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.boot.actuate.autoconfigure.web.server.ManagementPortType;
import org.springframework.boot.actuate.info.InfoEndpoint;
import org.springframework.boot.health.actuate.endpoint.HealthEndpoint;
import org.springframework.boot.micrometer.metrics.autoconfigure.export.prometheus.PrometheusScrapeEndpoint;
import org.springframework.boot.security.autoconfigure.actuate.web.reactive.EndpointRequest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.ReactiveAuthenticationManagerResolver;
import org.springframework.security.config.annotation.web.reactive.EnableWebFluxSecurity;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.server.resource.web.server.authentication.ServerBearerTokenAuthenticationConverter;
import org.springframework.security.web.server.SecurityWebFilterChain;
import org.springframework.security.web.server.authentication.ServerAuthenticationConverter;
import org.springframework.security.web.server.util.matcher.OrServerWebExchangeMatcher;
import org.springframework.security.web.server.util.matcher.PathPatternParserServerWebExchangeMatcher;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/**
 * L'UNIQUE chaine de securite de {@code graal-api}.
 *
 * <h2>Pourquoi une seule, et ici</h2>
 * <p>Les neuf anciens services declaraient chacun leur {@code ResourceServerConfig} annote
 * {@code @EnableWebFluxSecurity}. Reunis dans un contexte unique, cela ferait neuf beans
 * {@code springSecurityFilterChain} de meme nom — le demarrage echouerait, et
 * {@code allow-bean-definition-overriding} ferait pire : une seule politique d'acces, choisie au
 * hasard de l'ordre de lecture, s'appliquerait a toute l'API. Les neuf classes restent dans leurs
 * modules (elles ne sont importees par aucun {@code *Module}, donc inertes) jusqu'a ce que le
 * collapse des poms les supprime.</p>
 *
 * <h2>Ce que la reunion des politiques donne</h2>
 * <p>L'union des exceptions publiques des neuf services, et rien de plus :</p>
 * <ul>
 *   <li>{@code POST /api/v1/devices} — enregistrement d'un agent, il n'a pas encore de jeton.
 *       <strong>Public par decision</strong> (revue securite du 2026-09-29, option a) : le vrai
 *       controle est la signature de l'enrolement ({@code DeviceManager#createDevice}) ; le corps
 *       est borne par {@link DeviceRegistrationBodyLimit} (413). La limite de debit reste a faire ;</li>
 *   <li>{@code GET /api/v1/tenants/{id}?attribute=realm} — le lookup public tenant -> realm, dont
 *       la page de login du front a besoin AVANT toute authentification ;</li>
 *   <li>{@code POST /api/v1/tickets} — ouverture de ticket sans compte ;</li>
 *   <li>{@code GET /api/v1/docs} et {@code GET /api/v1/docs/assets/{asset}} — la page de documentation
 *       de l'API et ses fichiers statiques (D3, 2026-10-27) ; le contrat qu'elle affiche reste derrière un
 *       jeton, sauf {@value #API_DOCS_PUBLIC} ;</li>
 *   <li>les endpoints actuator {@code health} et {@code prometheus} (et {@code info} quand l'actuator a son
 *       propre port, voir {@link #actuatorPublicMatcher}).</li>
 * </ul>
 * <p>Tout le reste exige un jeton. Le point d'attention pour la relecture : cette classe
 * <strong>elargit</strong> la surface publique de chaque ancien service a l'union des quatre
 * exceptions, puisqu'il n'y a plus qu'un seul processus. C'est inherent au monolithe ; les quatre
 * routes ci-dessus sont celles qui etaient deja publiques quelque part.</p>
 */
/*
 * @Configuration EST INDISPENSABLE, et son absence ne se voyait pas.
 *
 * En Spring Security 6, @EnableWebFluxSecurity portait @Configuration en meta-annotation : la
 * classe etait donc un candidat du balayage de composants. En Spring Security 7.1.1 elle ne porte
 * plus que @Retention, @Target, @Documented et @Import (verifie au javap sur
 * spring-security-config-7.1.1.jar). Sans @Configuration explicite, cette classe n'est JAMAIS
 * enregistree, son bean springSecurityFilterChain n'existe pas, et Spring Boot fournit sa chaine
 * par defaut a la place : httpBasic, CSRF actif, anyExchange().authenticated().
 *
 * Mesure avant le correctif, sur l'image, contre une vraie base :
 *   GET /api/v1/tenants/graal-admin?attribute=realm -> 401, WWW-Authenticate: Basic realm="Realm"
 *   POST /api/v1/devices                            -> 403 (CSRF)
 * C'est-a-dire : la route publique dont la page de login a besoin etait fermee, ET toute la
 * securite multi-realm de graal-api etait du code mort. Une seule annotation.
 */
@Slf4j
@Configuration(proxyBeanMethods = false)
@EnableWebFluxSecurity
public class GraalSecurityConfig {

    public static final String TENANT_ID = "/api/v1/tenants/{tenant_id:[\\d|\\w|-]+}";
    public static final String DEVICE_ID = "/api/v1/devices/{device_id:[\\d|\\w|-]+}";
    public static final String TRIGGER_HOOK = "/api/v1/triggers/{trigger_id:[\\w-]+}/hooks";
    /** L'enrôlement edge par code et CSR (ADR 0085 §7) : public, corps et débit bornés comme POST /devices. */
    public static final String EDGE_ENROLL = "/api/v1/edge/enroll";
    /**
     * Le relais HTTPS KKDCP d'un KDC géré (lot KG2c, ADR 0114) : anonyme comme tout KKDCP (MS-KKDCP) — le contrôle est
     * Kerberos lui-même (pré-authentification PKINIT par le KDC) ; graal-api ne décode que l'enveloppe DER, relaie au
     * seul KDC de ce {@code proxyId}, corps et débits bornés (ManagedKdcManager#relay).
     */
    public static final String KDC_PROXY = "/api/v1/kerberos/kdcproxy/{proxyId}";
    /**
     * Le serveur SCIM d'un locataire (ADR 0121) : son annuaire (Microsoft Entra…) n'a pas de jeton graal ; le handler
     * exige le jeton SCIM du locataire ({@code ScimHandler}), comparé en temps constant à son empreinte, et rend le même
     * 401 SCIM à tout refus. Toutes les méthodes.
     */
    public static final String SCIM_SERVER = "/api/v1/scim/v2/{tenantId}/**";
    /** La page de la documentation de l'API ({@code ApiDocConfiguration}, D3 du 2026-10-27). */
    public static final String API_DOCS_PAGE = "/api/v1/docs";
    /** Vrai : le contrat de la documentation se lit sans jeton (chart {@code api.docs.public}, faux par défaut). */
    public static final String API_DOCS_PUBLIC = "graal.system.api-docs.public";

    /**
     * Routes joignables sans jeton. Union des quatre exceptions des anciens services.
     * {@code POST /api/v1/devices} y reste PAR DECISION (revue du 2026-09-29, option a) : signature
     * de l'enrolement + corps borne ({@link DeviceRegistrationBodyLimit}). Ne pas la retirer sans
     * rouvrir cette decision : un appareil qui s'enrole n'a pas de jeton. Decision tracee par
     * l'ADR 0027 (docs/adr/0027-les-devices-refonctionnent-enrolement-public-borne-et-signe.md).
     */
    public static final OrServerWebExchangeMatcher PUBLIC_MATCHER = new OrServerWebExchangeMatcher(
            new PathPatternParserServerWebExchangeMatcher("/api/v1/devices", HttpMethod.POST),
            new PathPatternParserServerWebExchangeMatcher("/api/v1/tickets", HttpMethod.POST),
            // Le défi ALTCHA qu'un ticket sans compte doit résoudre (SEC-8, 2026-10-06) : public comme
            // POST /tickets, sans état côté serveur (un HMAC), donc sans coût de base à l'émission.
            new PathPatternParserServerWebExchangeMatcher("/api/v1/tickets/challenge", HttpMethod.GET),
            // F7.4 (ADR 0063) : le modèle d'un endpoint pour son init `fetch-model`, qui n'a pas de jeton graal ;
            // le handler exige l'identifiant dérivé de CET endpoint (X-Graal-Endpoint-Token), sinon 404.
            new PathPatternParserServerWebExchangeMatcher("/serving/{tenant}/{endpoint}/model.zip", HttpMethod.GET),
            // Le webhook de Stripe (L01, ADR 0036) : appelé par Stripe, sans jeton ; c'est la signature
            // Stripe-Signature, vérifiée par l'adaptateur, qui l'authentifie (501 sans Stripe).
            new PathPatternParserServerWebExchangeMatcher("/api/v1/stripe/webhook", HttpMethod.POST),
            // F9.11 (2026-10-11) : domaine personnalise -> locataire et realm, avant toute connexion.
            new PathPatternParserServerWebExchangeMatcher("/api/v1/domains/{host}", HttpMethod.GET),
            // Marque blanche avant connexion (2026-11-17) : le logo televerse d'un locataire, lu par un <img>
            // (aucun jeton) ; contenu valide a l'ecriture, inerte, servi nosniff + CSP propre.
            new PathPatternParserServerWebExchangeMatcher("/api/v1/brand/{tenant}/logo", HttpMethod.GET),
            // Le webhook d'un déclencheur (2026-10-10, F3.11, ADR 0046) : l'appelant (une CI, un
            // service tiers) n'a pas de jeton graal ; le contrôle est la signature HMAC-SHA256 du corps
            // par le secret du déclencheur, l'horodatage borné et le corps borné (TriggerHandler#hook).
            new PathPatternParserServerWebExchangeMatcher(TRIGGER_HOOK, HttpMethod.POST),
            new PathPatternParserServerWebExchangeMatcher(KDC_PROXY, HttpMethod.POST),
            // Le serveur SCIM d'un locataire (ADR 0121) : authentifié par le jeton SCIM, vérifié par ScimHandler.
            new PathPatternParserServerWebExchangeMatcher(SCIM_SERVER),
            // Le pont YARN (ADR 0054) : hors contrat, appelé par le composant yarn-bridge avec le jeton de pont
            // du client Hadoop, que YarnApplications vérifie (signature, expiration, pont, identité).
            new PathPatternParserServerWebExchangeMatcher("/yarn/v1/**"),
            // L'edge (ADR 0085 §7) : l'enrôlement d'un boîtier par code et CSR (il n'a pas encore de jeton ;
            // le contrôle est le code à usage unique et la preuve de possession, corps et débit bornés comme
            // POST /devices), la clé publique de la plateforme et le script d'installation (sans secret).
            new PathPatternParserServerWebExchangeMatcher(EDGE_ENROLL, HttpMethod.POST),
            new PathPatternParserServerWebExchangeMatcher("/api/v1/edge/keys", HttpMethod.GET),
            new PathPatternParserServerWebExchangeMatcher("/api/v1/edge/install.sh", HttpMethod.GET),
            // Le hook rabbitmq_auth_backend_http (protocole §5), INTERNE : appelé par le broker seul, sans
            // jeton. EdgeHandler le refuse (404) dès qu'il arrive par l'Ingress (en-têtes de relais).
            new PathPatternParserServerWebExchangeMatcher("/internal/edge/broker/{kind}", HttpMethod.POST),
            // La documentation interactive du contrat (D3, 2026-10-27) : la page et ses fichiers statiques
            // (liste fermée, ApiDocAssets) ne disent rien de l'installation. Le CONTRAT qu'elle affiche
            // (/api/v1/docs/openapi.json) n'est PAS ici : jeton exigé, sauf publication (apiDocsContractMatcher).
            new PathPatternParserServerWebExchangeMatcher(API_DOCS_PAGE, HttpMethod.GET),
            new PathPatternParserServerWebExchangeMatcher(API_DOCS_PAGE + "/assets/{asset}", HttpMethod.GET),
            new AttributeRealmLookupMatcher()
    );

    /**
     * Le document OpenAPI de la documentation, public seulement si l'exploitant le PUBLIE
     * ({@value #API_DOCS_PUBLIC}). Fermé par défaut, décision D3 du 2026-10-27 : le contrat n'est pas
     * public (dépôt privé) et une instance exposée n'a pas à donner sans compte la carte complète de son
     * API (routes d'administration de la plateforme comprises) ni sa version ; la page reste lisible par
     * tout utilisateur connecté, qui reçoit de toute façon le client de la console.
     */
    static ServerWebExchangeMatcher apiDocsContractMatcher(boolean published) {
        return published
                ? new PathPatternParserServerWebExchangeMatcher(API_DOCS_PAGE + "/openapi.json", HttpMethod.GET)
                : exchange -> ServerWebExchangeMatcher.MatchResult.notMatch();
    }

    /**
     * Les routes publiques où un jeton présenté n'est PAS vérifié : il passe tel quel, non authentifié.
     * {@code POST /api/v1/tickets} n'y est plus (SEC-8, 2026-10-06) : un ticket SANS compte exige un défi
     * ALTCHA, AVEC compte non — il faut donc savoir qui appelle. Un jeton présenté y est vérifié (401
     * s'il est faux) ; sans jeton, l'appel reste anonyme et public. Avant, le jeton n'y était jamais
     * décodé : la console et l'administrateur de la plateforme y passaient pour anonymes.
     */
    static final OrServerWebExchangeMatcher TOKEN_PASSTHROUGH_MATCHER = new OrServerWebExchangeMatcher(
            new PathPatternParserServerWebExchangeMatcher("/api/v1/devices", HttpMethod.POST),
            new PathPatternParserServerWebExchangeMatcher("/api/v1/tickets/challenge", HttpMethod.GET),
            new PathPatternParserServerWebExchangeMatcher("/api/v1/stripe/webhook", HttpMethod.POST),
            new PathPatternParserServerWebExchangeMatcher("/api/v1/domains/{host}", HttpMethod.GET),
            new PathPatternParserServerWebExchangeMatcher("/api/v1/brand/{tenant}/logo", HttpMethod.GET),
            new PathPatternParserServerWebExchangeMatcher(EDGE_ENROLL, HttpMethod.POST),
            new PathPatternParserServerWebExchangeMatcher("/api/v1/edge/keys", HttpMethod.GET),
            new PathPatternParserServerWebExchangeMatcher("/api/v1/edge/install.sh", HttpMethod.GET),
            new PathPatternParserServerWebExchangeMatcher("/internal/edge/broker/{kind}", HttpMethod.POST),
            // ADR 0121 : le jeton SCIM n'est pas un JWT ; il passe tel quel, au handler (voir aussi bearerTokenConverter).
            new PathPatternParserServerWebExchangeMatcher(SCIM_SERVER),
            new AttributeRealmLookupMatcher()
    );

    /** Le serveur SCIM d'un locataire (ADR 0121) : aucun jeton n'y est évalué par la chaîne. */
    static final ServerWebExchangeMatcher SCIM_SERVER_MATCHER = new PathPatternParserServerWebExchangeMatcher(SCIM_SERVER);

    /**
     * Les deux seules routes ou l'en-tete {@code Authorization: GRAAL-HMAC-SHA256 ...} est accepte.
     * Hors de la, une signature d'agent est refusee et journalisee — c'est le garde-fou du legacy,
     * conserve tel quel. Ce que la signature couvre (et la fenetre anti-rejeu) : ADR 0027.
     */
    public static final OrServerWebExchangeMatcher DEVICE_MATCHER = new OrServerWebExchangeMatcher(
            new PathPatternParserServerWebExchangeMatcher(DEVICE_ID, HttpMethod.GET),
            new PathPatternParserServerWebExchangeMatcher(DEVICE_ID, HttpMethod.PATCH)
    );

    /**
     * Les endpoints actuator joignables sans jeton : le kubelet (sondes) et le vmagent (scrape) n'en ont pas.
     *
     * <p><strong>Port de gestion distinct</strong> ({@code management.server.port}, 8081 en cluster depuis le
     * 2026-10-19) : cette chaîne s'applique AUSSI au contexte enfant de gestion — mesuré par
     * {@code ManagementPortContextTest} (un endpoint non exposé y répond 401, pas 404). Les matchers
     * {@link EndpointRequest} n'y reconnaissent alors que les requêtes du port de gestion : sur le port de
     * l'API, {@code /actuator/**} n'existe plus et tombe dans {@code anyExchange().authenticated()}. Le port
     * de gestion n'est routé par aucun VirtualServer ni Ingress : {@code info} (version et commit) y est
     * public aussi.</p>
     *
     * <p><strong>Même port</strong> (boucle locale, défaut sans {@code GRAAL_MANAGEMENT_PORT}) : {@code health}
     * et {@code prometheus} seulement, comme avant ; {@code info} reste derrière un jeton, puisque ce port est
     * celui de l'API.</p>
     */
    static ServerWebExchangeMatcher actuatorPublicMatcher(ManagementPortType managementPortType) {
        return managementPortType == ManagementPortType.DIFFERENT
                ? EndpointRequest.to(HealthEndpoint.class, PrometheusScrapeEndpoint.class, InfoEndpoint.class)
                : EndpointRequest.to(HealthEndpoint.class, PrometheusScrapeEndpoint.class);
    }

    @Bean
    public SecurityWebFilterChain springSecurityFilterChain(
            ServerHttpSecurity http,
            ReactiveAuthenticationManagerResolver<ServerWebExchange> authenticationManagerResolver,
            @Value("${platform.workspace.domain:}") String workspaceDomain,
            ObjectProvider<WorkspaceProxyFilter> workspaceProxy,
            Environment environment) {

        ServerBearerTokenAuthenticationConverter bearer = new ServerBearerTokenAuthenticationConverter();
        ServerWebExchangeMatcher actuatorPublic = actuatorPublicMatcher(ManagementPortType.get(environment));

        http
                .cors(ServerHttpSecurity.CorsSpec::disable)
                .csrf(ServerHttpSecurity.CsrfSpec::disable)
                .authorizeExchange(exchanges -> exchanges
                        .matchers(PUBLIC_MATCHER).permitAll()
                        .matchers(apiDocsContractMatcher(environment.getProperty(API_DOCS_PUBLIC, Boolean.class, false))).permitAll()
                        // Espaces de travail (ADR 0028) : l'hôte d'un espace (<id>.<domaine des espaces>)
                        // est servi sur le cookie signé de CET espace, vérifié par WorkspaceProxyFilter
                        // (401 sans lui), jamais par un jeton : la chaîne le laisse passer. Sur l'hôte de
                        // l'application, POST /api/w/<id>/_session reste authentifié (anyExchange).
                        // Tout hôte sous le domaine des espaces : le relais le sert (il répond 404 à un
                        // hôte imbriqué ou invalide) ; relais coupé, RIEN n'y est servi, pas même avec un
                        // jeton. Décidé sur l'en-tête Host BRUT, jamais sur l'URI réécrite d'après
                        // Forwarded/X-Forwarded-Host (forgeables par le client).
                        .matchers(exchange -> WorkspaceHosts.isUnderDomain(
                                WorkspaceHosts.rawHost(exchange.getRequest().getHeaders().getFirst(HttpHeaders.HOST)), workspaceDomain)
                                ? ServerWebExchangeMatcher.MatchResult.match()
                                : ServerWebExchangeMatcher.MatchResult.notMatch())
                        .access((authentication, context) -> Mono.just(new AuthorizationDecision(workspaceProxy.getIfAvailable() != null)))
                        .matchers(actuatorPublic).permitAll()
                        .anyExchange().authenticated())
                .oauth2ResourceServer(rs -> rs
                        .authenticationManagerResolver(authenticationManagerResolver)
                        .bearerTokenConverter(exchange -> {
                            // Hôte d'un espace (ADR 0028) : aucun jeton n'y est évalué. Seul le cookie de
                            // l'espace compte, et le relais retire l'Authorization du navigateur.
                            if (WorkspaceHosts.isUnderDomain(
                                    WorkspaceHosts.rawHost(exchange.getRequest().getHeaders().getFirst(HttpHeaders.HOST)), workspaceDomain)) {
                                return Mono.empty();
                            }
                            String authorization = exchange.getRequest().getHeaders().getFirst(HttpHeaders.AUTHORIZATION);
                            if (StringUtils.isBlank(authorization)) {
                                return Mono.empty();
                            }
                            // Serveur SCIM (ADR 0121) : le jeton SCIM n'est pas un JWT, et un jeton mal formé ne doit
                            // pas sortir en 401 de la chaîne (autre forme) : c'est ScimHandler qui le juge, seul.
                            return SCIM_SERVER_MATCHER.matches(exchange).flatMap(scim -> scim.isMatch()
                                    ? Mono.<Authentication>empty()
                                    : credentials(exchange, authorization, bearer));
                        }));
        return http.build();
    }

    /** Ce que porte l'en-tête {@code Authorization} (non vide), hors du serveur SCIM. */
    static Mono<Authentication> credentials(ServerWebExchange exchange, String authorization, ServerBearerTokenAuthenticationConverter bearer) {
        if (authorization.startsWith("Bearer " + RunTokens.PREFIX)) {
            return runToken(exchange, bearer);
        }
        if (authorization.startsWith("Bearer " + TenantBasedReactiveAuthenticationManagerResolver.LLM_KEY_PREFIX)) {
            return llmKey(exchange, bearer);
        }
        if (authorization.startsWith("Bearer ")) {
            return bearer.convert(exchange);
        }
        if (authorization.startsWith(SignatureAuthenticationToken.SCHEME + " ")) {
            return deviceSignature(exchange);
        }
        return Mono.empty();
    }

    /**
     * Un jeton de run (ADR 0029) n'est lu que sous {@code /iceberg/} : ailleurs la requête est anonyme
     * (401) et c'est journalisé. Le résolveur refait le contrôle.
     */
    static Mono<Authentication> runToken(ServerWebExchange exchange, ServerBearerTokenAuthenticationConverter bearer) {
        if (TenantBasedReactiveAuthenticationManagerResolver.isRunTokenPath(exchange)) {
            return bearer.convert(exchange);
        }
        log.warn("Jeton de run presente hors de la facade Iceberg : {} {}",
                exchange.getRequest().getMethod(), exchange.getRequest().getPath());
        return Mono.empty();
    }

    /**
     * Une clé de projet de la passerelle LLM (ADR 0080) n'est lue que sous {@code /api/v1/llm/v1/} :
     * ailleurs la requête est anonyme (401) et c'est journalisé. Le résolveur refait le contrôle.
     */
    static Mono<Authentication> llmKey(ServerWebExchange exchange, ServerBearerTokenAuthenticationConverter bearer) {
        if (TenantBasedReactiveAuthenticationManagerResolver.isLlmKeyPath(exchange)) {
            return bearer.convert(exchange);
        }
        log.warn("Clé de passerelle LLM présentée hors de /api/v1/llm/v1/ : {} {}",
                exchange.getRequest().getMethod(), exchange.getRequest().getPath());
        return Mono.empty();
    }

    /**
     * Une signature d'appareil n'est lue que sur les deux routes de {@link #DEVICE_MATCHER} ; ailleurs
     * elle est ignoree (requete anonyme, donc 401) et journalisee.
     */
    static Mono<Authentication> deviceSignature(ServerWebExchange exchange) {
        return DEVICE_MATCHER.matches(exchange).flatMap(r -> {
            if (r.isMatch()) {
                return signedDeviceRequest(exchange);
            }
            log.warn("Signature d'appareil presentee sur une route qui ne l'accepte pas : {} {}",
                    exchange.getRequest().getMethod(), exchange.getRequest().getPath());
            return Mono.<Authentication>empty();
        });
    }

    /**
     * Le jeton d'une requete signee par un appareil : la signature ET les elements qu'elle couvre
     * (methode, chemin, locataire, date, nonce, empreinte du corps — ADR 0027). La verification est
     * faite par le domaine ({@code DeviceManager}), pas ici : il faut la cle publique de l'appareil.
     */
    static Mono<Authentication> signedDeviceRequest(ServerWebExchange exchange) {
        HttpHeaders headers = exchange.getRequest().getHeaders();
        String authorization = headers.getFirst(HttpHeaders.AUTHORIZATION);
        String value = StringUtils.trimToEmpty(StringUtils.removeStart(authorization, SignatureAuthenticationToken.SCHEME + " "));
        if (value.isEmpty()) {
            return Mono.empty();
        }
        return Mono.just(new SignatureAuthenticationToken(
                value,
                exchange.getRequest().getMethod().name(),
                // Une query n'est pas signee : elle entre dans le chemin presente au domaine, qui
                // ne correspond alors plus a celui de l'appareil — refus (revue du 2026-10-01, point 8).
                exchange.getRequest().getURI().getRawQuery() == null
                        ? exchange.getRequest().getURI().getRawPath()
                        : exchange.getRequest().getURI().getRawPath() + "?" + exchange.getRequest().getURI().getRawQuery(),
                headers.getFirst(TenantUtils.X_TENANT_ID),
                headers.getFirst(SignatureAuthenticationToken.DATE_HEADER),
                headers.getFirst(SignatureAuthenticationToken.NONCE_HEADER),
                headers.getFirst(SignatureAuthenticationToken.CONTENT_SHA256_HEADER)));
    }

    /**
     * Resolution du gestionnaire d'authentification par locataire : le realm Keycloak se deduit du
     * locataire porte par le jeton.
     *
     * <p>Type de retour EXACT (covariant) : l'AOT de Spring n'injecte les {@code @Value} des champs que
     * pour le type DECLARE du bean. Declare {@code ReactiveAuthenticationManagerResolver}, le binaire
     * natif laissait {@code keycloak.auth-endpoint} a nul et chaque requete authentifiee sortait en 500
     * « URI is not absolute » (2026-11-07, ADR 0107 « Natif »). Garde : {@code AotDeclaredBeanTypesContextTest}.</p>
     */
    /**
     * Le pare-feu de la chaîne (lu par {@code WebFluxSecurityConfiguration}) : strict, sauf le {@code /} encodé
     * dans les noms du catalogue ({@link CatalogPathFirewall}).
     */
    @Bean
    public CatalogPathFirewall serverWebExchangeFirewall() {
        return new CatalogPathFirewall();
    }

    @Bean
    public TenantBasedReactiveAuthenticationManagerResolver multiTenantAuthenticationManagerResolver(
            TenantManagerInputPort tenantManagerInputPort,
            UserRepositoryAdapter userRepositoryAdapter,
            ObjectProvider<RunTokenAuthenticator> runTokens,
            ObjectProvider<LlmKeyAuthenticator> llmKeys) {
        TenantBasedReactiveAuthenticationManagerResolver resolver = new TenantBasedReactiveAuthenticationManagerResolver(
                tenantManagerInputPort::findTenantById,
                t2 -> userRepositoryAdapter.findUserByRemoteUserId(t2.getT1(), t2.getT2()),
                t2 -> userRepositoryAdapter.findUserById(t2.getT1(), t2.getT2()),
                exchange -> TOKEN_PASSTHROUGH_MATCHER.matches(exchange).map(r -> r.isMatch()),
                Mono::just);
        // Jetons de run de la façade REST Iceberg (ADR 0029) : seulement si la façade est montée.
        RunTokenAuthenticator authenticator = runTokens.getIfAvailable();
        if (authenticator != null) {
            resolver.setRunTokenAuthentication(authenticator::authenticate);
        }
        // Clés de projet de la passerelle LLM (ADR 0080) : seulement si le domaine ai est monté.
        LlmKeyAuthenticator keys = llmKeys.getIfAvailable();
        if (keys != null) {
            resolver.setLlmKeyAuthentication(keys::authenticate);
        }
        return resolver;
    }

    /**
     * {@code GET /api/v1/tenants/{id}?attribute=realm} : public, mais UNIQUEMENT avec ce parametre.
     * Sans lui, la route rend la fiche complete du locataire et doit rester authentifiee — d'ou le
     * {@code AND} entre le parametre et le chemin, repris tel quel de {@code tenant/server}.
     */
    static final class AttributeRealmLookupMatcher
            extends org.springframework.security.web.server.util.matcher.AndServerWebExchangeMatcher {

        AttributeRealmLookupMatcher() {
            super(exchange -> "realm".equalsIgnoreCase(exchange.getRequest().getQueryParams().getFirst("attribute"))
                            ? MatchResult.match()
                            : MatchResult.notMatch(),
                    new PathPatternParserServerWebExchangeMatcher(TENANT_ID, HttpMethod.GET));
        }
    }
}
