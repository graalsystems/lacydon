package graal.systems.tenant.jdbc;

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

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import graal.systems.common.config.PlatformDefaultConfig;
import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import graal.systems.core.adapter.TenantSecretStore;
import graal.systems.core.json.JsonUtils;
import graal.systems.tenant.adapter.TenantRegistryAdapter;
import io.r2dbc.spi.Row;
import io.r2dbc.spi.RowMetadata;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.Set;
import java.util.function.BiFunction;

import static org.springframework.r2dbc.core.Parameter.fromOrEmpty;

@Slf4j
@Service
public class R2dbcTenantRegistryAdapterImpl implements TenantRegistryAdapter {

    private final DatabaseClient databaseClient;

    /** Le coffre des locataires (ADR 0015) ; la logique de frontiere est dans {@link TenantMetadataSecrets}. */
    private final TenantMetadataSecrets secrets;

    private final PlatformDefaultConfig platformDefaultConfig;
    @Getter
    private final ObjectMapper objectMapper;

    @Autowired
    public R2dbcTenantRegistryAdapterImpl(DatabaseClient databaseClient, TenantSecretStore tenantSecretStore,
                                          PlatformDefaultConfig platformDefaultConfig, ObjectMapper objectMapper) {
        this.databaseClient = databaseClient;
        this.secrets = new TenantMetadataSecrets(tenantSecretStore);
        this.platformDefaultConfig = platformDefaultConfig;
        this.objectMapper = objectMapper;
    }

    public final BiFunction<Row, RowMetadata, Tenant> tenantMapper = (row, meta) -> {
        Tenant tenant = new Tenant();
        tenant.setId(row.get("id", String.class));
        tenant.setName(row.get("name", String.class));
        tenant.setEmail(row.get("email", String.class));
        tenant.setRealm(row.get("realm", String.class));
        tenant.setDescription(row.get("description", String.class));
        tenant.setSku(row.get("sku", String.class));
        // Écrit à la création, jamais relu jusqu'au 2026-10-02 : tout locataire relu perdait son type
        // (`standard`, `trial`…). Trouvé en faisant enfin tourner R2dbcTenantRegistryAdapterImplIntegrationTests.
        tenant.setType(row.get("type", String.class));
        tenant.setCreated(row.get("created", Instant.class));
        tenant.setUpdated(row.get("updated", Instant.class));
        Metadata notProcessedMetadata = JsonUtils.parseJson(getObjectMapper(), row.get("metadata", String.class), new TypeReference<>() {
        });
        tenant.setMetadata(notProcessedMetadata);
        return tenant;
    };

    public void setDefaultMetadata(Tenant tenant, String key) {
        if (tenant.getMetadata() != null && tenant.getMetadata().any().get(key) == null) {
            tenant.getMetadata().set(key, this.platformDefaultConfig.getMetadatas().get(key));
        }
    }

    /**
     * Ouvre les secrets a la lecture (ADR 0015). Avant : ne faisait quelque chose que si le
     * locataire portait {@code vault-endpoint}, et relisait alors chaque sentinelle dans Vault. La
     * forme de la valeur suffit maintenant a savoir quoi ouvrir, quel que soit le magasin.
     */
    private Tenant processMetadata(Tenant tenant) {
        tenant.setMetadata(this.secrets.open(tenant, tenant.getMetadata()));
        return tenant;
    }

    @Transactional(readOnly = false)
    @Override
    public Mono<Tenant> createTenant(Tenant tenant) {
        return this.databaseClient
                .sql("""
                        insert into s_tenant.tenant (
                            id,
                            description,
                            metadata,
                            sku,
                            realm,
                            name,
                            email,
                            type,
                            created,
                            updated
                        ) values (
                            :id,
                            :description,
                            :metadata,
                            :sku,
                            :realm,
                            :name,
                            :email,
                            :type,
                            :created, 
                            :updated
                        )
                        """)
                .bind("id", tenant.getId())
                .bind("description", fromOrEmpty(tenant.getDescription(), String.class))
                // Scelle aussi a la creation : une cle nommee comme un secret, posee par le corps
                // du POST, partait en clair (ADR 0015 ; TenantMetadataSecrets#isSecretByName).
                .bind("metadata", fromOrEmpty(tenant.getMetadata() == null ? null : JsonUtils.toJson(this.objectMapper, this.secrets.forStorage(tenant, Set.of()), new TypeReference<>() {
                }), String.class))
                // `bind(nom, null)` n'est PAS une liaison a NULL : le pilote R2DBC leve
                //   IllegalArgumentException: Value for parameter sku must not be null.
                //   Use bindNull(...) instead.
                // Mesure du 2026-09-25 : POST /api/v1/tenants -> 500, APRES que le realm
                // Keycloak ait ete cree. Le locataire n'existait donc que d'un cote.
                // `description` et `metadata` etaient deja passes par fromOrEmpty ; les quatre
                // colonnes facultatives qui suivent ne l'etaient pas. Un champ omis par l'appelant
                // doit s'ecrire NULL en base, pas faire echouer la requete.
                .bind("name", fromOrEmpty(tenant.getName(), String.class))
                .bind("email", fromOrEmpty(tenant.getEmail(), String.class))
                .bind("sku", fromOrEmpty(tenant.getSku(), String.class))
                .bind("realm", tenant.getRealm())
                .bind("created", tenant.getCreated())
                .bind("updated", tenant.getUpdated())
                .bind("type", fromOrEmpty(tenant.getType(), String.class))
                .then()
                .thenReturn(tenant)
                .map(t -> {
                    PlatformDefaultConfig.METADATA_KEYS.stream()
                            .forEach(key -> setDefaultMetadata(t, key));
                    return t;
                })
                .map(this::processMetadata);
    }

    /**
     * Rescelle avant d'ecrire (ADR 0015). La ligne courante est relue d'abord : c'est elle qui
     * sait quelles cles etaient scellees quand l'objet a perdu son marquage dans un aller-retour
     * JSON ({@code PATCH}). Voir {@link TenantMetadataSecrets#forStorage}.
     */
    @Override
    public Mono<Tenant> updateTenant(Tenant tenant) {
        return this.databaseClient
                .sql("select metadata from s_tenant.tenant where id = :tenant_id")
                .bind("tenant_id", tenant.getId())
                .map((row, meta) -> {
                    String json = row.get("metadata", String.class);
                    Metadata stored = JsonUtils.parseJson(getObjectMapper(), json, new TypeReference<Metadata>() {
                    });
                    return this.secrets.sealedKeys(stored);
                })
                .one()
                .defaultIfEmpty(Set.of())
                .flatMap(previouslySealed -> {
                    Metadata forStorage = this.secrets.forStorage(tenant, previouslySealed);
                    return this.databaseClient
                            .sql("""
                                    update s_tenant.tenant set 
                                    name = :name,
                                    description = :description, 
                                    metadata = :metadata,
                                    updated = :updated
                                    where id = :id
                                    """)
                            // Meme raison qu'au-dessus : un PATCH qui ne cite pas `name` le laisse a null.
                            .bind("name", fromOrEmpty(tenant.getName(), String.class))
                            .bind("description", fromOrEmpty(tenant.getDescription(), String.class))
                            .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, forStorage, new TypeReference<>() {
                            }), String.class))
                            .bind("updated", tenant.getUpdated())
                            .bind("id", tenant.getId())
                            .then();
                })
                .thenReturn(tenant);
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<Tenant> findTenants() {
        String sql = "select * from s_tenant.tenant order by created desc";
        return this.databaseClient
                .sql(sql)
                .map(tenantMapper)
                .all()
                .map(tenant -> {
                    PlatformDefaultConfig.METADATA_KEYS.stream()
                            .forEach(key -> setDefaultMetadata(tenant, key));
                    return tenant;
                })
                .map(this::processMetadata);
    }

    @Transactional(readOnly = true)
    @Override
    public Mono<Tenant> findTenantById(String tenantId) {
        return this.databaseClient
                .sql("select * from s_tenant.tenant where id = :tenant_id")
                .bind("tenant_id", tenantId)
                .map(this.tenantMapper)
                .one()
//                .switchIfEmpty(Mono.error(StandardErrorCodes.TENANT_NOT_FOUND.wrapAsException(tenantId)))
                .map(tenant -> {
                    PlatformDefaultConfig.METADATA_KEYS.stream()
                            .forEach(key -> setDefaultMetadata(tenant, key));
                    return tenant;
                })
                .map(this::processMetadata);
    }

    @Transactional(readOnly = false)
    @Override
    public Mono<Void> deleteTenantById(String tenantId) {
        return this.databaseClient
                .sql("delete from s_tenant.tenant where id = :tenant_id")
                .bind("tenant_id", tenantId)
                .then();
    }

}
