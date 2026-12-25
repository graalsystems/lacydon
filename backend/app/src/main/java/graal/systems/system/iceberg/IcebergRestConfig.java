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
 * The Iceberg REST facade (ADR 0029), mounted by {@code WorkloadsModule.SystemDomain} under the domain
 * flag. Without {@code graal.iceberg.jdbc-url}, every route answers 501
 * {@code feature_disabled: iceberg} (in Iceberg's error format).
 *
 * <p>Routes OUTSIDE the {@code /api/v1} contract: their contract is Iceberg's REST Catalog protocol.
 * The VirtualServer of {@code deploy/graal} does NOT route {@code /iceberg}: the facade is only reachable
 * from inside the cluster ({@code graal-run} runs, through the run NetworkPolicy).</p>
 *
 * <p>NOT {@code @Configuration}, like {@code MlflowProxyConfig}: loaded by the {@code @Import}
 * only.</p>
 */
public class IcebergRestConfig {

    public static final String PREFIX = "/iceberg/{tenant_id}/v1";
    /** Issuance of a run token (ADR 0029), outside the Iceberg protocol. */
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
     * The run tokens (ADR 0029). Dedicated key {@code graal.iceberg.run-token-key} (at least
     * 32 bytes); derivation from the S3 key is only an explicit local fallback.
     */
    /** Lot L07 (F5.3): the tenant's Iceberg tables, for graal's catalog. */
    @Bean
    public graal.systems.system.adapter.IcebergTableCatalogAdapter icebergTableListing(IcebergCatalogs catalogs, PolarisCatalog polarisCatalog,
                                                                                      LakeFiles lakeFiles) {
        return new IcebergTableListing(catalogs, polarisCatalog, lakeFiles::governed);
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

    /** The same run tokens, for the MLflow proxy of the job's project (ADR 0042 §2). */
    @Bean
    public graal.systems.system.adapter.RunTokenIssuer runTokenIssuer(RunTokenAuthenticator icebergRunTokenAuthenticator, JobManagerInputPort jobs) {
        return new IcebergRunTokenIssuer(icebergRunTokenAuthenticator.tokens(), jobs);
    }

    /** ADR 0136: what the access rules of the lake ask before the files of a table are handed over. */
    @Bean
    public LakeFiles lakeFiles(org.springframework.beans.factory.ObjectProvider<graal.systems.system.port.LakeAccessInputPort> access,
                               org.springframework.beans.factory.ObjectProvider<graal.systems.system.adapter.LakeCatalogAdapter> catalog,
                               @Value("${graal.datawarehouse.trino.catalog:iceberg}") String engineCatalog) {
        return new LakeFiles(access::getIfAvailable, catalog::getIfAvailable, engineCatalog.isBlank() ? "iceberg" : engineCatalog);
    }

    @Bean
    public IcebergRestHandler icebergRestHandler(IcebergCatalogs catalogs, RbacService rbac, TenantManagerInputPort tenants,
                                                 RunTokenAuthenticator runTokens, JobManagerInputPort jobs,
                                                 PolarisCatalog polarisCatalog, LakeFiles lakeFiles,
                                                 @Value("${graal.iceberg.sts-role-arn:}") String stsRoleArn,
                                                 @Value("${graal.iceberg.tenant-isolation-required:true}") boolean isolationRequired,
                                                 @Value("${graal.iceberg.polaris.run-relay:true}") boolean polarisRelay) {
        // ADR 0029 §5: signatures with STS credentials bounded to the tenant prefix, and the
        // bucket policy that refuses copies, ACLs and grants (measured on RGW 19.2 on 2026-10-02).
        TenantS3Isolation isolation = catalogs.enabled()
                ? new TenantS3Isolation(catalogs.settings, stsRoleArn, catalogs.warehouseBucket()) : null;
        return new IcebergRestHandler(catalogs, rbac, tenants, runTokens.tokens(), jobs).withIsolation(isolation, isolationRequired)
                .withPolaris(polarisCatalog, polarisRelay).withLakeFiles(lakeFiles);
    }

    /** The relay of Polaris's Iceberg REST API for runs (rest mode), BEFORE the security chain. */
    @Bean
    public IcebergPolarisRelay icebergPolarisRelay(PolarisCatalog polarisCatalog,
                                                   @Value("${graal.iceberg.polaris.run-relay:true}") boolean polarisRelay,
                                                   IcebergTablePurges icebergTablePurges, RunTokenAuthenticator icebergRunTokenAuthenticator,
                                                   TenantManagerInputPort tenants, LakeFiles lakeFiles) {
        // ADR 0117 (#446): no purge goes to Polaris; graal-api does it, at a capped rate.
        return new IcebergPolarisRelay(polarisCatalog, polarisRelay)
                .withPurges(icebergTablePurges, icebergRunTokenAuthenticator, tenants)
                .withLakeFiles(lakeFiles, tenants);
    }

    // ── ADR 0117 (#446): table purges, done by graal-api and not by Polaris ─────────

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
     * The purge loop: armed if there is a lake and graal-api has an S3 access to it ({@link LakeStorage}: Polaris's RGW
     * account, {@code POLARIS_S3_*}, or that of the JDBC catalog). Without access, purges stay queued.
     */
    @Bean
    public IcebergPurgeWorker icebergPurgeWorker(PolarisCatalog polarisCatalog, IcebergCatalogs catalogs,
                                                 R2dbcIcebergPurgeStore icebergPurgeStore, IcebergPurgeSettings icebergPurgeSettings,
                                                 @Value("${graal.iceberg.sts-role-arn:}") String stsRoleArn) {
        LakeStorage storage = LakeStorage.of(polarisCatalog.settings(), catalogs.settings, stsRoleArn);
        return new IcebergPurgeWorker(icebergPurgeStore, storage.purger(icebergPurgeSettings), icebergPurgeSettings,
                () -> polarisCatalog.enabled() || catalogs.enabled());
    }

    /** What a deleted tenant leaves in the lake. */
    @Bean
    public graal.systems.system.adapter.TenantLakeAdapter icebergTenantLake(PolarisCatalog polarisCatalog, IcebergCatalogs catalogs,
                                                                           R2dbcIcebergPurgeStore icebergPurgeStore,
                                                                           IcebergPurgeSettings icebergPurgeSettings,
                                                                           @Value("${graal.iceberg.sts-role-arn:}") String stsRoleArn) {
        LakeStorage storage = LakeStorage.of(polarisCatalog.settings(), catalogs.settings, stsRoleArn);
        return new IcebergTenantLake(polarisCatalog, catalogs, icebergPurgeStore, storage.purger(icebergPurgeSettings), storage,
                icebergPurgeSettings.enabled());
    }

    // ── ADR 0135: maintenance of lake tables, on the tenant's dedicated Trino ──────

    @Bean
    public IcebergMaintenanceSettings icebergMaintenanceSettings(
            @Value("${graal.iceberg.maintenance.enabled:true}") boolean enabled,
            @Value("${graal.iceberg.maintenance.interval:PT10S}") java.time.Duration interval,
            @Value("${graal.iceberg.maintenance.concurrency:4}") int concurrency,
            @Value("${graal.iceberg.maintenance.statement-timeout:PT1H}") java.time.Duration statementTimeout,
            @Value("${graal.iceberg.maintenance.lease:PT10M}") java.time.Duration lease,
            @Value("${graal.iceberg.maintenance.engine-wait:PT24H}") java.time.Duration engineWait,
            @Value("${graal.iceberg.maintenance.engine-retry:PT1M}") java.time.Duration engineRetry,
            @Value("${graal.iceberg.maintenance.conflict-retry:PT30S}") java.time.Duration conflictRetry,
            @Value("${graal.iceberg.maintenance.max-takeovers:3}") int maxTakeovers,
            @Value("${graal.iceberg.maintenance.history-retention-days:180}") int historyRetentionDays) {
        return new IcebergMaintenanceSettings(enabled, interval, concurrency, statementTimeout, lease, engineWait, engineRetry,
                conflictRetry, maxTakeovers, java.time.Duration.ofDays(historyRetentionDays));
    }

    @Bean
    public R2dbcIcebergMaintenanceStore icebergMaintenanceStore(org.springframework.r2dbc.core.DatabaseClient databaseClient) {
        return new R2dbcIcebergMaintenanceStore(databaseClient);
    }

    /** The input port: add-on modules may call it to plan maintenance. */
    @Bean
    public IcebergMaintenances icebergMaintenances(R2dbcIcebergMaintenanceStore icebergMaintenanceStore,
                                                   org.springframework.beans.factory.ObjectProvider<graal.systems.system.adapter.IcebergMaintenanceEngineAdapter> engine,
                                                   IcebergMaintenanceSettings icebergMaintenanceSettings) {
        return new IcebergMaintenances(icebergMaintenanceStore,
                engine.getIfAvailable(() -> graal.systems.system.adapter.IcebergMaintenanceEngineAdapter.ABSENT), icebergMaintenanceSettings);
    }

    @Bean
    public IcebergMaintenanceWorker icebergMaintenanceWorker(
            R2dbcIcebergMaintenanceStore icebergMaintenanceStore,
            org.springframework.beans.factory.ObjectProvider<graal.systems.system.adapter.IcebergMaintenanceEngineAdapter> engine,
            TenantManagerInputPort tenants,
            org.springframework.beans.factory.ObjectProvider<graal.systems.jdbc.cluster.LeaderElection> leadership,
            IcebergMaintenanceSettings icebergMaintenanceSettings) {
        return new IcebergMaintenanceWorker(icebergMaintenanceStore,
                engine.getIfAvailable(() -> graal.systems.system.adapter.IcebergMaintenanceEngineAdapter.ABSENT), tenants,
                leadership.getIfAvailable(() -> graal.systems.jdbc.cluster.LeaderElection.ALWAYS), icebergMaintenanceSettings);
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
            throw new IllegalStateException("graal.iceberg.polaris.reverse (rollback) requires graal.iceberg.catalog=jdbc — ADR 0084 §5");
        }
        return new PolarisSettings(m, url, catalog, realm, shadowRegister, reconcileEvery,
                new PolarisSettings.Storage(bucket, keyPrefix, endpoint, endpointInternal, region, stsRoleArn, stsEndpoint,
                        accessKey, secretKey), facadeFrozen, reverse);
    }

    /**
     * Polaris seen from graal-api: OIDC issuer (ES256 key), administration client, projection of
     * permissions. Always defined — without a key or URL, {@link PolarisCatalog#enabled()} is false and the
     * routes answer 501. {@code rest} mode without Polaris: graal-api REFUSES to start (a flag
     * that promises an absent catalog must not pass for green).
     */
    /** The {@code iceberg} catalog of dedicated Trinos (ADR 0113): scheduler port, implemented here. */
    @Bean
    public DedicatedIcebergCatalogs dedicatedIcebergCatalogs(
            org.springframework.beans.factory.ObjectProvider<PolarisCatalog> polaris,
            org.springframework.beans.factory.ObjectProvider<IcebergCatalogs> catalogs,
            @Value("${graal.iceberg.s3-path-style:true}") boolean pathStyle,
            org.springframework.beans.factory.ObjectProvider<graal.systems.system.adapter.DataWarehouseRepositoryAdapter> warehouses,
            @Value("${graal.datawarehouse.iceberg.api-port:8080}") int apiPort,
            org.springframework.beans.factory.ObjectProvider<graal.systems.system.port.LakeAccessInputPort> lake,
            @Value("${graal.lake.engine-decisions:auto}") String engineDecisions) {
        return new DedicatedIcebergCatalogs(polaris, catalogs, pathStyle, warehouses, apiPort, lake, engineDecisions);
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
            throw new IllegalStateException("graal.iceberg.catalog=rest requires Polaris (GRAAL_ICEBERG_POLARIS_URL) AND "
                    + "the OIDC issuer (GRAAL_ICEBERG_OIDC_ISSUER, ICEBERG_CATALOG_SIGNING_KEY) — ADR 0087");
        }
        if (settings.enabled() && issuer == null) {
            org.slf4j.LoggerFactory.getLogger(IcebergRestConfig.class).warn("Polaris declared ({}) but the OIDC issuer has no key "
                    + "(ICEBERG_CATALOG_SIGNING_KEY): nothing is projected, no token issued", settings.url());
        }
        PolarisCatalog polaris = new PolarisCatalog(settings, issuer, client, rbac, tenants, catalogs);
        // Point 5 of the review: the engine registry (existence + secret generation), shared by the token, the relay
        // and the reconciliation. A deleted warehouse no longer has a generation: no more token, no more permissions.
        polaris.setEngineDirectory((tenant, dwhId) -> {
            graal.systems.system.adapter.DataWarehouseRepositoryAdapter repository = warehouses.getIfAvailable();
            return repository == null ? reactor.core.publisher.Mono.empty()
                    : repository.findDataWarehouseById(tenant, dwhId)
                    .flatMap(dw -> repository.engineSecretGeneration(tenant, dwhId));
        });
        return polaris;
    }

    /** The routes of the OIDC issuer (discovery, JWKS, tokens), BEFORE the security chain. */
    @Bean
    public IcebergOidcEndpoints icebergOidcEndpoints(PolarisCatalog polarisCatalog, RunTokenAuthenticator icebergRunTokenAuthenticator,
                                                     TenantManagerInputPort tenants, LakeFiles lakeFiles,
                                                     @Value("${graal.iceberg.oidc.trino-client-secret:}") String trinoSecret,
                                                     @Value("${graal.iceberg.polaris.run-relay:true}") boolean polarisRelay) {
        // ADR 0104 lot 2: the dedicated Trino of a warehouse only obtains a token while the warehouse exists
        // (PolarisCatalog#engines).
        return new IcebergOidcEndpoints(polarisCatalog, icebergRunTokenAuthenticator, tenants, trinoSecret)
                .withLakeFiles(lakeFiles, polarisRelay);
    }

    /**
     * The periodic reconciliation (leader replica): bucket policy, catalog, projected permissions,
     * shadow registration. The policy is that of the facade ({@link TenantS3Isolation}), set again here
     * too because in {@code rest} mode the facade hardly signs anything anymore.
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
                // ADR 0084 §5: registration and reverse reconciliation have NO route — they are
                // driven by flags (shadow-register, facade-frozen, reverse), through git and ArgoCD, and
                // run by the periodic reconciliation of the leader replica (PolarisReconciler).
                .build();
    }

    /**
     * The tenant comes from the PATH ({@code /iceberg/<tenant>/v1/...}) and is copied into
     * {@code X-Tenant} BEFORE the security chain, which chooses the realm from this header: a token
     * of realm A on the path of tenant B is refused (401). Same pattern as the MLflow proxy.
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
            // The DECODED path, segment by segment, is the one the router dispatches on:
            // `/%69ceberg/...` counts there as `/iceberg/...` (control review of 2026-10-02, point 10).
            String decoded = decodedPath(exchange.getRequest().getPath().pathWithinApplication());
            if (decoded.startsWith("/iceberg/") || decoded.equals("/iceberg") || path.startsWith("/iceberg/") || path.equals("/iceberg")) {
                // INTERNAL only (ADR 0029): a request that came through an NGINX ingress carries X-Real-IP
                // (set, overwritten, by the ingress). A run reaches the Service directly, without it. 404:
                // we do not tell the outside that the facade exists (review of 2026-10-02, point 10).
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
