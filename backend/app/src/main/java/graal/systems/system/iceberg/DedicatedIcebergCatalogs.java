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
import graal.systems.system.adapter.EngineWriterCredentialsAdapter;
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
 * Le catalogue {@code iceberg} d'un Trino DÉDIÉ (ADR 0104, lot 2) : le moteur lit et écrit les tables du lac du locataire
 * à travers le RELAIS de graal-api vers Polaris, sous un principal PROPRE à l'entrepôt ({@code engine-<entrepôt>}).
 *
 * <ul>
 *   <li>Droits : un rôle PROPRE au moteur ({@code t_<locataire>__engine-<entrepôt>}), borné à l'espace
 *       {@code t_<locataire>} — lire, créer et écrire des tables, {@code TABLE_DROP} —, jamais {@code CATALOG_MANAGE_CONTENT}
 *       (voir {@link PolarisCatalog#ENGINE_PRIVILEGES}) ; les rôles {@code t_<locataire>__read|edit} restent aux jetons de graal.</li>
 *   <li>Identifiants S3 : VENDUS par Polaris, table par table, bornés au préfixe de l'espace ; le moteur n'a aucune clé S3.</li>
 *   <li>Secret : {@code client_id:client_secret} dans le Secret du moteur (clé {@value DedicatedEngineCatalogAdapter#CREDENTIAL_KEY}), jamais dans un
 *       manifeste ; le secret se dérive (HKDF) de la clé de signature et de la GÉNÉRATION de la ligne de l'entrepôt
 *       ({@link IcebergOidcIssuer#engineSecret}) ; il change quand le moteur arrêté est repris.</li>
 *   <li>Réseau : graal-api (relais) et le RGW en /32, rien d'autre.</li>
 * </ul>
 */
@Slf4j
public class DedicatedIcebergCatalogs implements DedicatedEngineCatalogAdapter, EngineWriterCredentialsAdapter {

    /** Le nom du catalogue dans le moteur, et du fichier {@code iceberg.properties}. */
    public static final String CATALOG = "iceberg";

    private final ObjectProvider<PolarisCatalog> polaris;
    private final ObjectProvider<IcebergCatalogs> catalogs;
    private final boolean pathStyle;
    private final ObjectProvider<DataWarehouseRepositoryAdapter> warehouses;
    private final int apiPort;

    public DedicatedIcebergCatalogs(ObjectProvider<PolarisCatalog> polaris, ObjectProvider<IcebergCatalogs> catalogs,
                                    @Value("${graal.iceberg.s3-path-style:true}") boolean pathStyle,
                                    ObjectProvider<DataWarehouseRepositoryAdapter> warehouses,
                                    @Value("${graal.datawarehouse.iceberg.api-port:8080}") int apiPort) {
        this.polaris = polaris;
        this.catalogs = catalogs;
        this.pathStyle = pathStyle;
        this.warehouses = warehouses;
        this.apiPort = apiPort;
    }

    /** Polaris maître du catalogue, joignable, avec une clé de signature : sinon pas de catalogue {@code iceberg}. */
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
        // Le moteur est créé AVANT l'insertion de la ligne de l'entrepôt : ligne absente = génération 0 (défaut de la colonne),
        // jamais un Mono vide (revue du 2026-11-07 : aucun moteur ne se créait, un secret scellé restait orphelin).
        return generation.defaultIfEmpty(0).map(g -> {
            String credential = IcebergOidcIssuer.subjectOf(tenantId, PolarisCatalog.enginePrincipalId(dwhId))
                    + ":" + issuer.engineSecret(tenantId, dwhId, g);
            // ADR 0113, suite 2 : les comptes graal_writer et graal_reader suivent la MÊME génération que le secret du moteur.
            return Optional.of(new Resolved(model, credential, issuer.engineWriterPassword(tenantId, dwhId, g),
                    issuer.engineReaderPassword(tenantId, dwhId, g),
                    Set.of(hostPort(storage.endpoint()))));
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

    /** La dérivation d'un mot de passe de compte du moteur, pour une génération. */
    @FunctionalInterface
    interface AccountPassword {
        String derive(IcebergOidcIssuer issuer, String tenantId, String dwhId, int generation);
    }

    /**
     * Les candidats, lus à CHAQUE appel depuis la ligne de l'entrepôt (jamais une génération gardée en mémoire) : la
     * génération courante, puis la précédente (moteur en cours de redémarrage après une rotation), puis la 0 (moteur
     * déployé avant la suite 2 de l'ADR 0113, tourné depuis sans réécriture de {@code password.db}). Ligne absente :
     * génération 0. Vide sans catalogue REST.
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
            log.warn("Principal du Trino dédié {} non supprimé de Polaris : {}", dwhId, e.toString());
            return Mono.empty();
        });
    }

    static String hostPort(String endpoint) {
        URI uri = URI.create(endpoint.contains("://") ? endpoint : "https://" + endpoint);
        int port = uri.getPort() > 0 ? uri.getPort() : "http".equalsIgnoreCase(uri.getScheme()) ? 80 : 443;
        return uri.getHost() + ":" + port;
    }
}
