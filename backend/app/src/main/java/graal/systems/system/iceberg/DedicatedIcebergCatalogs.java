package graal.systems.system.iceberg;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.system.TenantSchemas;
import graal.systems.system.adapter.DataWarehouseRepositoryAdapter;
import graal.systems.system.adapter.DedicatedEngineCatalogAdapter;
import graal.systems.system.adapter.EngineDecisionKeysAdapter;
import graal.systems.system.adapter.EngineWriterCredentialsAdapter;
import graal.systems.system.port.LakeAccessInputPort;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The {@code iceberg} catalog of a DEDICATED Trino (ADR 0104, lot 2): the engine reads and writes the tables of
 * the
 * tenant's datalake through graal-api's RELAY to Polaris, under a principal SPECIFIC to the warehouse
 * ({@code engine-<warehouse>}).
 *
 * <ul>
 *   <li>Permissions: a role SPECIFIC to the engine ({@code t_<tenant>__engine-<warehouse>}), bounded to the
 *     namespace
 *       {@code t_<tenant>} — read, create and write tables, {@code TABLE_DROP} —, never {@code
 *       CATALOG_MANAGE_CONTENT}
 *       (see {@link PolarisCatalog#ENGINE_PRIVILEGES}); the roles {@code t_<tenant>__read|edit} stay with
 *       graal's
 *       tokens.</li>
 *   <li>S3 credentials: VENDED by Polaris, table by table, bounded to the namespace prefix; the engine has no S3
 *     key.</li>
 *   <li>Secret: {@code client_id:client_secret} in the engine's Secret (key {@value
 *     DedicatedEngineCatalogAdapter#CREDENTIAL_KEY}), never in a
 *       manifest; the secret is derived (HKDF) from the signing key and the GENERATION of the warehouse row
 *       ({@link IcebergOidcIssuer#engineSecret}); it changes when the stopped engine is resumed.</li>
 *   <li>Network: graal-api (relay) and the RGW as /32, nothing else.</li>
 * </ul>
 */
@Slf4j
public class DedicatedIcebergCatalogs implements DedicatedEngineCatalogAdapter, EngineWriterCredentialsAdapter, EngineDecisionKeysAdapter {

    /** The name of the catalog in the engine, and of the {@code iceberg.properties} file. */
    public static final String CATALOG = "iceberg";

    private final ObjectProvider<PolarisCatalog> polaris;
    private final ObjectProvider<IcebergCatalogs> catalogs;
    private final boolean pathStyle;
    private final ObjectProvider<DataWarehouseRepositoryAdapter> warehouses;
    private final int apiPort;
    private final ObjectProvider<LakeAccessInputPort> lake;
    /** {@code always}: engines ask before each read even when no module narrows or records them. */
    private final boolean decisionsAlways;
    /**
     * The SQL endpoint for BI tools (ADR 0139) only serves an engine that asks: turning it on implies {@code always},
     * and opens to the sessions of the lake the lists a driver reads.
     */
    private boolean sqlEndpoint;

    public DedicatedIcebergCatalogs(ObjectProvider<PolarisCatalog> polaris, ObjectProvider<IcebergCatalogs> catalogs,
                                    @Value("${graal.iceberg.s3-path-style:true}") boolean pathStyle,
                                    ObjectProvider<DataWarehouseRepositoryAdapter> warehouses,
                                    @Value("${graal.datawarehouse.iceberg.api-port:8080}") int apiPort,
                                    ObjectProvider<LakeAccessInputPort> lake,
                                    @Value("${graal.lake.engine-decisions:auto}") String engineDecisions) {
        String mode = StringUtils.defaultIfBlank(StringUtils.trim(engineDecisions), "auto");
        if (!"auto".equals(mode) && !"always".equals(mode)) {
            throw new IllegalStateException("graal.lake.engine-decisions is auto or always, not " + mode);
        }
        this.lake = lake;
        this.decisionsAlways = "always".equals(mode);
        this.polaris = polaris;
        this.catalogs = catalogs;
        this.pathStyle = pathStyle;
        this.warehouses = warehouses;
        this.apiPort = apiPort;
    }

    @Value("${graal.lake.sql-endpoint.enabled:false}")
    void setSqlEndpoint(boolean enabled) {
        this.sqlEndpoint = enabled;
    }

    /** Polaris master of the catalog, reachable, with a signing key: otherwise no {@code iceberg} catalog. */
    PolarisCatalog restCatalog() {
        PolarisCatalog catalog = this.polaris.getIfAvailable();
        if (catalog == null || !catalog.enabled() || !catalog.rest() || catalog.issuer() == null) {
            return null;
        }
        return catalog;
    }

    @Override
    public Mono<Optional<Resolved>> resolve(Tenant tenant, String dwhId) {
        PolarisCatalog catalog = restCatalog();
        IcebergCatalogs icebergs = this.catalogs.getIfAvailable();
        if (catalog == null || icebergs == null) {
            return Mono.just(Optional.empty());
        }
        String api = StringUtils.removeEnd(StringUtils.trimToEmpty(icebergs.apiUrl()), "/");
        PolarisSettings settings = catalog.settings();
        PolarisSettings.Storage storage = settings.storage();
        if (api.isEmpty() || storage == null || StringUtils.isBlank(storage.endpoint())) {
            return Mono.just(Optional.empty());
        }
        IcebergOidcIssuer issuer = catalog.issuer();
        String tenantId = tenant.getId();
        Map<String, Object> model = new LinkedHashMap<>();
        model.put("catalog", CATALOG);
        model.put("uri", api + "/iceberg/" + tenantId + "/polaris");
        model.put("warehouse", settings.catalog());
        model.put("oauthUri", api + "/iceberg/" + tenantId + "/v1/oauth/tokens");
        model.put("scope", IcebergOidcIssuer.SCOPE);
        model.put("schema", TenantSchemas.of(tenant));
        model.put("s3Endpoint", storage.endpoint());
        model.put("s3Region", StringUtils.defaultIfBlank(storage.region(), "us-east-1"));
        model.put("pathStyle", this.pathStyle);
        model.put("writer", WRITER_USER);
        model.put("reader", READER_USER);
        model.put("apiPort", this.apiPort);
        DataWarehouseRepositoryAdapter repository = this.warehouses.getIfAvailable();
        Mono<Integer> generation = repository == null ? Mono.just(0) : repository.engineSecretGeneration(tenant, dwhId);
        // The engine is created BEFORE the warehouse row is inserted: row absent = generation 0 (the column default),
        // never an empty Mono (review of 2026-11-07: no engine was created, a sealed secret was left orphaned).
        return generation.defaultIfEmpty(0).map(g -> {
            String credential = IcebergOidcIssuer.subjectOf(tenantId, PolarisCatalog.enginePrincipalId(dwhId))
                    + ":" + issuer.engineSecret(tenantId, dwhId, g);
            // ADR 0113, follow-up 2: graal_writer and graal_reader accounts follow the SAME generation as the engine secret.
            LakeAccessInputPort reads = this.lake.getIfAvailable();
            Decisions decisions = this.decisionsAlways || this.sqlEndpoint || (reads != null && reads.isGoverned())
                    ? new Decisions(api + "/api/v1/lake-decisions/" + tenantId + "/" + dwhId, issuer.engineDecisionKey(tenantId, dwhId, g), this.sqlEndpoint)
                    : null;
            return Optional.of(new Resolved(model, credential, issuer.engineWriterPassword(tenantId, dwhId, g),
                    issuer.engineReaderPassword(tenantId, dwhId, g),
                    Set.of(hostPort(storage.endpoint())), decisions));
        });
    }

    @Override
    public Mono<Optional<Resolved>> rotate(Tenant tenant, String dwhId) {
        DataWarehouseRepositoryAdapter repository = this.warehouses.getIfAvailable();
        if (repository == null) {
            return resolve(tenant, dwhId);
        }
        return repository.rotateEngineSecretGeneration(tenant, dwhId).then(Mono.defer(() -> resolve(tenant, dwhId)));
    }

    @Override
    public Mono<Integer> generation(Tenant tenant, String dwhId) {
        DataWarehouseRepositoryAdapter repository = this.warehouses.getIfAvailable();
        return repository == null ? Mono.just(0) : repository.engineSecretGeneration(tenant, dwhId).defaultIfEmpty(0);
    }

    @Override
    public Mono<Optional<Resolved>> rotate(Tenant tenant, String dwhId, int expected) {
        DataWarehouseRepositoryAdapter repository = this.warehouses.getIfAvailable();
        if (repository == null) {
            return resolve(tenant, dwhId);
        }
        return repository.rotateEngineSecretGenerationFrom(tenant, dwhId, expected)
                .switchIfEmpty(Mono.error(() -> graal.systems.system.StandardErrorCodes.DATAWAREHOUSE_ROTATION_IN_PROGRESS.conflict(dwhId)))
                .then(Mono.defer(() -> resolve(tenant, dwhId)));
    }

    @Override
    public Mono<Void> restoreGeneration(Tenant tenant, String dwhId, int from, int to) {
        DataWarehouseRepositoryAdapter repository = this.warehouses.getIfAvailable();
        return repository == null ? Mono.empty() : repository.restoreEngineSecretGeneration(tenant, dwhId, from, to);
    }

    @Override
    public String catalog() {
        return CATALOG;
    }

    @Override
    public String writerUser() {
        return WRITER_USER;
    }

    @Override
    public Mono<List<String>> writerPasswords(Tenant tenant, String dataWarehouseId) {
        return candidates(tenant, dataWarehouseId, IcebergOidcIssuer::engineWriterPassword);
    }

    @Override
    public String readerUser() {
        return READER_USER;
    }

    @Override
    public Mono<List<String>> readerPasswords(Tenant tenant, String dataWarehouseId) {
        return candidates(tenant, dataWarehouseId, IcebergOidcIssuer::engineReaderPassword);
    }

    /**
     * The current generation and the previous one (an engine being replaced after a rotation), never generation 0 by
     * default: unlike the passwords, no engine carries a key that was not rewritten with its generation. A warehouse
     * without a row has no engine to answer.
     */
    @Override
    public Mono<List<String>> decisionKeys(Tenant tenant, String dwhId) {
        PolarisCatalog catalog = restCatalog();
        DataWarehouseRepositoryAdapter repository = this.warehouses.getIfAvailable();
        if (catalog == null || repository == null) {
            return Mono.just(List.of());
        }
        return repository.engineSecretGeneration(tenant, dwhId)
                .map(g -> new LinkedHashSet<>(List.of(g, Math.max(0, g - 1))).stream()
                        .map(gen -> catalog.issuer().engineDecisionKey(tenant.getId(), dwhId, gen))
                        .toList())
                .defaultIfEmpty(List.of());
    }

    /** The derivation of an engine account password, for a generation. */
    @FunctionalInterface
    interface AccountPassword {
        String derive(IcebergOidcIssuer issuer, String tenantId, String dwhId, int generation);
    }

    /**
     * The candidates, read on EVERY call from the warehouse row (never a generation held in memory): the
     * current generation, then the previous one (engine restarting after a rotation), then 0 (engine
     * deployed before follow-up 2 of ADR 0113, rotated since without rewriting {@code password.db}). Row absent:
     * generation 0. Empty without a REST catalog.
     */
    Mono<List<String>> candidates(Tenant tenant, String dwhId, AccountPassword account) {
        PolarisCatalog catalog = restCatalog();
        if (catalog == null) {
            return Mono.just(List.of());
        }
        DataWarehouseRepositoryAdapter repository = this.warehouses.getIfAvailable();
        Mono<Integer> generation = repository == null ? Mono.just(0) : repository.engineSecretGeneration(tenant, dwhId);
        return generation.defaultIfEmpty(0).map(g -> {
            Set<Integer> generations = new LinkedHashSet<>(List.of(g, Math.max(0, g - 1), 0));
            List<String> out = new ArrayList<>();
            generations.forEach(gen -> out.add(account.derive(catalog.issuer(), tenant.getId(), dwhId, gen)));
            return List.copyOf(out);
        });
    }

    @Override
    public Mono<Void> ensurePrincipal(Tenant tenant, String dwhId) {
        PolarisCatalog catalog = restCatalog();
        return catalog == null ? Mono.empty() : catalog.createEnginePrincipal(tenant, dwhId);
    }

    @Override
    public Mono<Void> dropPrincipal(Tenant tenant, String dwhId) {
        PolarisCatalog catalog = restCatalog();
        if (catalog == null) {
            return Mono.empty();
        }
        return catalog.deleteEnginePrincipal(tenant, dwhId).onErrorResume(e -> {
            log.warn("Principal of dedicated Trino {} not deleted from Polaris: {}", dwhId, e.toString());
            return Mono.empty();
        });
    }

    static String hostPort(String endpoint) {
        URI uri = URI.create(endpoint.contains("://") ? endpoint : "https://" + endpoint);
        int port = uri.getPort() > 0 ? uri.getPort() : "http".equalsIgnoreCase(uri.getScheme()) ? 80 : 443;
        return uri.getHost() + ":" + port;
    }
}
