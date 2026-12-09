package graal.systems.system.iceberg;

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

import graal.systems.rest.TenantUtils;
import graal.systems.security.rbac.RbacService;
import graal.systems.system.port.JobManagerInputPort;
import graal.systems.system.port.TenantManagerInputPort;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.core.Ordered;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.web.reactive.function.server.RequestPredicates;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.server.WebFilter;

/**
 * La façade REST Iceberg (ADR 0029), montée par {@code WorkloadsModule.SystemDomain} sous le drapeau
 * du domaine. Sans {@code graal.iceberg.jdbc-url}, chaque route répond 501
 * {@code feature_disabled: iceberg} (au format d'erreur d'Iceberg).
 *
 * <p>Routes HORS du contrat {@code /api/v1} : leur contrat est le protocole REST Catalog d'Iceberg.
 * Le VirtualServer de {@code deploy/graal} ne route PAS {@code /iceberg} : la façade n'est joignable
 * que depuis le cluster (runs de {@code graal-run}, par la NetworkPolicy de run).</p>
 *
 * <p>PAS {@code @Configuration}, comme {@code MlflowProxyConfig} : chargée par l'{@code @Import}
 * seulement.</p>
 */
public class IcebergRestConfig {

    public static final String PREFIX = "/iceberg/{tenant_id}/v1";
    /** Émission d'un jeton de run (ADR 0029), hors du protocole Iceberg. */
    public static final String RUN_TOKEN_PATH = "/iceberg/{tenant_id}/run-token";

    @Bean
    public IcebergCatalogs icebergCatalogs(
            @Value("${graal.iceberg.jdbc-url:}") String jdbcUrl,
            @Value("${graal.iceberg.jdbc-user:}") String jdbcUser,
            @Value("${graal.iceberg.jdbc-password:}") String jdbcPassword,
            @Value("${graal.iceberg.catalog-name:graal}") String catalogName,
            @Value("${graal.iceberg.warehouse:s3://graal-iceberg/}") String warehouse,
            @Value("${graal.iceberg.s3-endpoint:}") String s3Endpoint,
            @Value("${graal.iceberg.s3-public-endpoint:}") String s3PublicEndpoint,
            @Value("${graal.iceberg.s3-region:us-east-1}") String s3Region,
            @Value("${graal.iceberg.s3-access-key:}") String s3AccessKey,
            @Value("${graal.iceberg.s3-secret-key:}") String s3SecretKey,
            @Value("${graal.api.internal-url:}") String apiUrl) {
        return new IcebergCatalogs(new IcebergSettings(jdbcUrl, jdbcUser, jdbcPassword, catalogName, warehouse,
                s3Endpoint, s3PublicEndpoint.isBlank() ? s3Endpoint : s3PublicEndpoint, s3Region,
                s3AccessKey, s3SecretKey, apiUrl));
    }

    /**
     * Les jetons de run (ADR 0029). Clé dédiée {@code graal.iceberg.run-token-key} (au moins
     * 32 octets) ; la dérivation depuis la clé S3 n'est qu'un repli local explicite.
     */
    /** Lot L07 (F5.3) : les tables Iceberg du locataire, pour le catalogue de graal. */
    @Bean
    public graal.systems.system.adapter.IcebergTableCatalogAdapter icebergTableListing(IcebergCatalogs catalogs, PolarisCatalog polarisCatalog) {
        return new IcebergTableListing(catalogs, polarisCatalog);
    }

    @Bean
    public RunTokenAuthenticator icebergRunTokenAuthenticator(
            IcebergCatalogs catalogs,
            @Value("${graal.iceberg.run-token-key:}") String runTokenKey,
            @Value("${graal.iceberg.run-token-key-derivation-allowed:false}") boolean derivationAllowed,
            @Value("${graal.iceberg.run-token-max-lifetime:PT24H}") java.time.Duration maxLifetime,
            JobManagerInputPort jobs, TenantManagerInputPort tenants) {
        return new RunTokenAuthenticator(
                RunTokens.of(runTokenKey, catalogs.settings.s3SecretKey(), derivationAllowed, maxLifetime).orElse(null), jobs, tenants);
    }

    /** Les mêmes jetons de run, pour le proxy MLflow du projet du job (ADR 0042 §2). */
    @Bean
    public graal.systems.system.adapter.RunTokenIssuer runTokenIssuer(RunTokenAuthenticator icebergRunTokenAuthenticator, JobManagerInputPort jobs) {
        return new IcebergRunTokenIssuer(icebergRunTokenAuthenticator.tokens(), jobs);
    }

    @Bean
    public IcebergRestHandler icebergRestHandler(IcebergCatalogs catalogs, RbacService rbac, TenantManagerInputPort tenants,
                                                 RunTokenAuthenticator runTokens, JobManagerInputPort jobs,
                                                 PolarisCatalog polarisCatalog,
                                                 @Value("${graal.iceberg.sts-role-arn:}") String stsRoleArn,
                                                 @Value("${graal.iceberg.tenant-isolation-required:true}") boolean isolationRequired,
                                                 @Value("${graal.iceberg.polaris.run-relay:true}") boolean polarisRelay) {
        // ADR 0029 §5 : signatures avec des identifiants STS bornés au préfixe du locataire, et la
        // politique du bucket qui refuse copies, ACL et grants (mesuré sur RGW 19.2 le 2026-10-02).
        TenantS3Isolation isolation = catalogs.enabled()
                ? new TenantS3Isolation(catalogs.settings, stsRoleArn, catalogs.warehouseBucket()) : null;
        return new IcebergRestHandler(catalogs, rbac, tenants, runTokens.tokens(), jobs).withIsolation(isolation, isolationRequired)
                .withPolaris(polarisCatalog, polarisRelay);
    }

    /** Le relais de l'API Iceberg REST de Polaris pour les runs (mode rest), AVANT la chaîne de sécurité. */
    @Bean
    public IcebergPolarisRelay icebergPolarisRelay(PolarisCatalog polarisCatalog,
                                                   @Value("${graal.iceberg.polaris.run-relay:true}") boolean polarisRelay,
                                                   IcebergTablePurges icebergTablePurges, RunTokenAuthenticator icebergRunTokenAuthenticator,
                                                   TenantManagerInputPort tenants) {
        // ADR 0117 (#446) : aucune purge ne part chez Polaris ; graal-api la fait, à débit plafonné.
        return new IcebergPolarisRelay(polarisCatalog, polarisRelay)
                .withPurges(icebergTablePurges, icebergRunTokenAuthenticator, tenants);
    }

    // ── ADR 0117 (#446) : les purges de tables, faites par graal-api et non par Polaris ─────────

    @Bean
    public IcebergPurgeSettings icebergPurgeSettings(
            @Value("${graal.iceberg.purge.enabled:true}") boolean enabled,
            @Value("${graal.iceberg.purge.interval:PT5S}") java.time.Duration interval,
            @Value("${graal.iceberg.purge.batch-size:500}") int batchSize,
            @Value("${graal.iceberg.purge.objects-per-second:500}") int objectsPerSecond,
            @Value("${graal.iceberg.purge.lease:PT10M}") java.time.Duration lease,
            @Value("${graal.iceberg.purge.max-attempts:5}") int maxAttempts,
            @Value("${graal.iceberg.purge.default-policy:allowed}") String defaultPolicy) {
        return new IcebergPurgeSettings(enabled, interval, batchSize, objectsPerSecond, lease, maxAttempts,
                IcebergPurgeSettings.Policy.parse(defaultPolicy));
    }

    @Bean
    public R2dbcIcebergPurgeStore icebergPurgeStore(org.springframework.r2dbc.core.DatabaseClient databaseClient) {
        return new R2dbcIcebergPurgeStore(databaseClient);
    }

    @Bean
    public IcebergTablePurges icebergTablePurges(PolarisCatalog polarisCatalog, R2dbcIcebergPurgeStore icebergPurgeStore, RbacService rbac,
                                                 IcebergPurgeSettings icebergPurgeSettings) {
        return new IcebergTablePurges(polarisCatalog, icebergPurgeStore, rbac, icebergPurgeSettings);
    }

    /**
     * La boucle des purges : armée si Polaris l'est en mode {@code rest} et que graal-api a l'accès S3 du catalogue
     * (le compte RGW de Polaris, {@code POLARIS_S3_*}, et son rôle STS). Sans accès, les purges restent en file.
     */
    @Bean
    public IcebergPurgeWorker icebergPurgeWorker(PolarisCatalog polarisCatalog, R2dbcIcebergPurgeStore icebergPurgeStore,
                                                 IcebergPurgeSettings icebergPurgeSettings) {
        PolarisSettings.Storage st = polarisCatalog.settings().storage();
        IcebergTablePurger purger = st.credentialsPresent() && org.apache.commons.lang3.StringUtils.isNoneBlank(st.bucket(), st.internalEndpoint())
                ? new IcebergTablePurger(icebergPurgeSettings, st.bucket(), st.keyPrefix(), IcebergTablePurger.stsScoped(st))
                : null;
        return new IcebergPurgeWorker(icebergPurgeStore, purger, icebergPurgeSettings,
                () -> polarisCatalog.enabled() && polarisCatalog.rest());
    }

    // ── ADR 0087 : Polaris, catalogue Iceberg REST ─────────────────────────────────────────────

    @Bean
    public PolarisSettings polarisSettings(
            @Value("${graal.iceberg.catalog:jdbc}") String mode,
            @Value("${graal.iceberg.polaris.url:}") String url,
            @Value("${graal.iceberg.polaris.catalog:graal}") String catalog,
            @Value("${graal.iceberg.polaris.realm:POLARIS}") String realm,
            @Value("${graal.iceberg.polaris.shadow-register:false}") boolean shadowRegister,
            @Value("${graal.iceberg.polaris.reconcile-interval:PT5M}") java.time.Duration reconcileEvery,
            @Value("${graal.iceberg.polaris.storage.bucket:}") String bucket,
            @Value("${graal.iceberg.polaris.storage.key-prefix:}") String keyPrefix,
            @Value("${graal.iceberg.polaris.storage.endpoint:}") String endpoint,
            @Value("${graal.iceberg.polaris.storage.endpoint-internal:}") String endpointInternal,
            @Value("${graal.iceberg.polaris.storage.region:us-east-1}") String region,
            @Value("${graal.iceberg.polaris.storage.sts-role-arn:}") String stsRoleArn,
            @Value("${graal.iceberg.polaris.storage.sts-endpoint:}") String stsEndpoint,
            @Value("${graal.iceberg.polaris.storage.access-key:}") String accessKey,
            @Value("${graal.iceberg.polaris.storage.secret-key:}") String secretKey,
            @Value("${graal.iceberg.facade-frozen:false}") boolean facadeFrozen,
            @Value("${graal.iceberg.polaris.reverse:false}") boolean reverse) {
        PolarisSettings.Mode m = PolarisSettings.Mode.parse(mode);
        if (reverse && m == PolarisSettings.Mode.REST) {
            throw new IllegalStateException("graal.iceberg.polaris.reverse (retour arrière) exige graal.iceberg.catalog=jdbc — ADR 0084 §5");
        }
        return new PolarisSettings(m, url, catalog, realm, shadowRegister, reconcileEvery,
                new PolarisSettings.Storage(bucket, keyPrefix, endpoint, endpointInternal, region, stsRoleArn, stsEndpoint,
                        accessKey, secretKey), facadeFrozen, reverse);
    }

    /**
     * Polaris vu de graal-api : émetteur OIDC (clé ES256), client d'administration, projection des
     * droits. Toujours défini — sans clé ou sans URL, {@link PolarisCatalog#enabled()} est faux et les
     * routes répondent 501. Mode {@code rest} sans Polaris : graal-api REFUSE de démarrer (un drapeau
     * qui promet un catalogue absent ne doit pas passer pour vert).
     */
    /** Le catalogue {@code iceberg} des Trino dédiés (ADR 0113) : port de l'ordonnanceur, implémenté ici. */
    @Bean
    public DedicatedIcebergCatalogs dedicatedIcebergCatalogs(
            org.springframework.beans.factory.ObjectProvider<PolarisCatalog> polaris,
            org.springframework.beans.factory.ObjectProvider<IcebergCatalogs> catalogs,
            @Value("${graal.iceberg.s3-path-style:true}") boolean pathStyle,
            org.springframework.beans.factory.ObjectProvider<graal.systems.system.adapter.DataWarehouseRepositoryAdapter> warehouses,
            @Value("${graal.datawarehouse.iceberg.api-port:8080}") int apiPort) {
        return new DedicatedIcebergCatalogs(polaris, catalogs, pathStyle, warehouses, apiPort);
    }

    @Bean
    public PolarisCatalog polarisCatalog(PolarisSettings settings, IcebergCatalogs catalogs, RbacService rbac,
                                         TenantManagerInputPort tenants,
                                         org.springframework.beans.factory.ObjectProvider<graal.systems.system.adapter.DataWarehouseRepositoryAdapter> warehouses,
                                         @Value("${graal.iceberg.oidc.issuer:}") String issuerUrl,
                                         @Value("${graal.iceberg.oidc.signing-key:}") String signingKey,
                                         @Value("${graal.iceberg.oidc.previous-signing-key:}") String previousKey,
                                         @Value("${graal.iceberg.oidc.token-lifetime:PT10M}") java.time.Duration lifetime) {
        IcebergOidcIssuer issuer = IcebergOidcIssuer.of(issuerUrl, signingKey, previousKey, lifetime).orElse(null);
        PolarisClient client = settings.enabled() && issuer != null ? new PolarisClient(settings, issuer) : null;
        if (settings.rest() && client == null) {
            throw new IllegalStateException("graal.iceberg.catalog=rest exige Polaris (GRAAL_ICEBERG_POLARIS_URL) ET "
                    + "l'émetteur OIDC (GRAAL_ICEBERG_OIDC_ISSUER, ICEBERG_CATALOG_SIGNING_KEY) — ADR 0087");
        }
        if (settings.enabled() && issuer == null) {
            org.slf4j.LoggerFactory.getLogger(IcebergRestConfig.class).warn("Polaris déclaré ({}) mais l'émetteur OIDC n'a pas de clé "
                    + "(ICEBERG_CATALOG_SIGNING_KEY) : rien n'est projeté, aucun jeton émis", settings.url());
        }
        PolarisCatalog polaris = new PolarisCatalog(settings, issuer, client, rbac, tenants, catalogs);
        // Point 5 de la revue : le registre des moteurs (existence + génération du secret), partagé par le jeton, le relais
        // et la réconciliation. Un entrepôt supprimé n'a plus de génération : plus de jeton, plus de droits.
        polaris.setEngineDirectory((tenant, dwhId) -> {
            graal.systems.system.adapter.DataWarehouseRepositoryAdapter repository = warehouses.getIfAvailable();
            return repository == null ? reactor.core.publisher.Mono.empty()
                    : repository.findDataWarehouseById(tenant, dwhId)
                    .flatMap(dw -> repository.engineSecretGeneration(tenant, dwhId));
        });
        return polaris;
    }

    /** Les routes de l'émetteur OIDC (découverte, JWKS, jetons), AVANT la chaîne de sécurité. */
    @Bean
    public IcebergOidcEndpoints icebergOidcEndpoints(PolarisCatalog polarisCatalog, RunTokenAuthenticator icebergRunTokenAuthenticator,
                                                     TenantManagerInputPort tenants,
                                                     @Value("${graal.iceberg.oidc.trino-client-secret:}") String trinoSecret) {
        // ADR 0104 lot 2 : le Trino dédié d'un entrepôt n'obtient de jeton que tant que l'entrepôt existe (PolarisCatalog#engines).
        return new IcebergOidcEndpoints(polarisCatalog, icebergRunTokenAuthenticator, tenants, trinoSecret);
    }

    /**
     * La réconciliation périodique (réplique leader) : politique du bucket, catalogue, droits projetés,
     * enregistrement d'ombre. La politique est celle de la façade ({@link TenantS3Isolation}), reposée ici
     * aussi parce qu'en mode {@code rest} la façade ne signe presque plus rien.
     */
    @Bean
    public PolarisReconciler polarisReconciler(PolarisCatalog polarisCatalog,
                                               org.springframework.beans.factory.ObjectProvider<graal.systems.jdbc.cluster.JdbcConnections> connections,
                                               IcebergRestHandler icebergRestHandler) {
        return new PolarisReconciler(polarisCatalog, connections, () -> {
            TenantS3Isolation isolation = icebergRestHandler.isolation();
            if (isolation != null && isolation.configured()) {
                isolation.ensureBucketPolicy();
            }
        });
    }

    @Bean
    public RouterFunction<ServerResponse> icebergRestRouterFunction(IcebergRestHandler h) {
        return RouterFunctions.route()
                .POST(RUN_TOKEN_PATH, h::runToken)
                .GET(PREFIX + "/config", h::config)
                .POST(PREFIX + "/aws/s3/sign", h::sign)
                .GET(PREFIX + "/namespaces", h::listNamespaces)
                .POST(PREFIX + "/namespaces", h::createNamespace)
                .GET(PREFIX + "/namespaces/{namespace}", h::loadNamespace)
                .HEAD(PREFIX + "/namespaces/{namespace}", h::namespaceExists)
                .GET(PREFIX + "/namespaces/{namespace}/tables", h::listTables)
                .POST(PREFIX + "/namespaces/{namespace}/tables", h::createTable)
                .GET(PREFIX + "/namespaces/{namespace}/tables/{table}", h::loadTable)
                .HEAD(PREFIX + "/namespaces/{namespace}/tables/{table}", h::tableExists)
                .POST(PREFIX + "/namespaces/{namespace}/tables/{table}", h::updateTable)
                .DELETE(PREFIX + "/namespaces/{namespace}/tables/{table}", h::dropTable)
                .POST(PREFIX + "/namespaces/{namespace}/tables/{table}/metrics", h::reportMetrics)
                // ADR 0084 §5 : enregistrement et réconciliation inverse n'ont PAS de route — ils sont
                // pilotés par drapeaux (shadow-register, facade-frozen, reverse), par git et ArgoCD, et
                // joués par la réconciliation périodique de la réplique leader (PolarisReconciler).
                .build();
    }

    /**
     * Le locataire vient du CHEMIN ({@code /iceberg/<locataire>/v1/...}) et est recopié dans
     * {@code X-Tenant} AVANT la chaîne de sécurité, qui choisit le realm d'après cet en-tête : un jeton
     * du realm A sur le chemin du locataire B est refusé (401). Même patron que le proxy MLflow.
     */
    @Bean
    public WebFilter icebergTenantHeaderFilter() {
        return new IcebergTenantHeaderFilter();
    }

    static final class IcebergTenantHeaderFilter implements WebFilter, Ordered {
        @Override
        public reactor.core.publisher.Mono<Void> filter(org.springframework.web.server.ServerWebExchange exchange,
                                                       org.springframework.web.server.WebFilterChain chain) {
            String path = exchange.getRequest().getPath().pathWithinApplication().value();
            // Le chemin DÉCODÉ, segment par segment, est celui sur lequel le routeur aiguille :
            // `/%69ceberg/...` y vaut `/iceberg/...` (revue de contrôle du 2026-10-02, point 10).
            String decoded = decodedPath(exchange.getRequest().getPath().pathWithinApplication());
            if (decoded.startsWith("/iceberg/") || decoded.equals("/iceberg") || path.startsWith("/iceberg/") || path.equals("/iceberg")) {
                // INTERNE seulement (ADR 0029) : une requête passée par un ingress NGINX porte X-Real-IP
                // (posé, écrasé, par l'ingress). Un run joint le Service directement, sans lui. 404 :
                // on ne dit pas à l'extérieur que la façade existe (revue du 2026-10-02, point 10).
                if (exchange.getRequest().getHeaders().containsHeader("X-Real-IP")
                        || exchange.getRequest().getHeaders().containsHeader("X-Forwarded-For")
                        || exchange.getRequest().getHeaders().containsHeader("Forwarded")) {
                    exchange.getResponse().setStatusCode(org.springframework.http.HttpStatus.NOT_FOUND);
                    return exchange.getResponse().setComplete();
                }
            }
            String tenant = tenantOf(path);
            if (tenant == null) {
                return chain.filter(exchange);
            }
            ServerHttpRequest request = exchange.getRequest().mutate().headers(h -> h.set(TenantUtils.X_TENANT_ID, tenant)).build();
            return chain.filter(exchange.mutate().request(request).build());
        }

        static String decodedPath(org.springframework.http.server.PathContainer path) {
            StringBuilder b = new StringBuilder();
            for (org.springframework.http.server.PathContainer.Element e : path.elements()) {
                b.append(e instanceof org.springframework.http.server.PathContainer.PathSegment seg ? seg.valueToMatch() : e.value());
            }
            return b.toString().toLowerCase(java.util.Locale.ROOT);
        }

        static String tenantOf(String path) {
            if (!path.startsWith("/iceberg/") || path.startsWith(IcebergOidcEndpoints.BASE + "/")) {
                return null;
            }
            String[] segments = path.split("/", 4);
            return segments.length < 4 || segments[2].isBlank() ? null : segments[2];
        }

        @Override
        public int getOrder() {
            return -200;
        }
    }
}
