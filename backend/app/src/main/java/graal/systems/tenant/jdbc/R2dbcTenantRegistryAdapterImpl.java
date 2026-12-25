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
import graal.systems.tenant.FormerTenant;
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

    /** The tenant vault (ADR 0015); the boundary logic is in {@link TenantMetadataSecrets}. */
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
        // Written at creation, never read back until 2026-10-02: every tenant read back lost its type
        // (`standard`, `trial`…). Found when R2dbcTenantRegistryAdapterImplIntegrationTests was finally run.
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
     * Opens secrets on read (ADR 0015). Before: only did something if the tenant carried
     * {@code vault-endpoint}, and then reread each sentinel in Vault. The shape of the value is now
     * enough to know what to open, whatever the store.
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
                // Also seals at creation: a key named like a secret, set by the body of the
                // POST, went in clear text (ADR 0015; TenantMetadataSecrets#isSecretByName).
                .bind("metadata", fromOrEmpty(tenant.getMetadata() == null ? null : JsonUtils.toJson(this.objectMapper, this.secrets.forStorage(tenant, Set.of()), new TypeReference<>() {
                }), String.class))
                // `bind(name, null)` is NOT a NULL binding: the R2DBC driver throws
                //   IllegalArgumentException: Value for parameter sku must not be null.
                //   Use bindNull(...) instead.
                // Measured on 2026-09-25: POST /api/v1/tenants -> 500, AFTER the Keycloak
                // realm had been created. The tenant therefore existed on one side only.
                // `description` and `metadata` already went through fromOrEmpty; the four
                // optional columns that follow did not. A field omitted by the caller
                // must be written as NULL in the database, not make the query fail.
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
     * Reseals before writing (ADR 0015). The current row is read back first: it is the one that
     * knows which keys were sealed when the object lost its marking in a JSON round trip
     * ({@code PATCH}). See {@link TenantMetadataSecrets#forStorage}.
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
                            // Same reason as above: a PATCH that does not mention `name` leaves it null.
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

    @Transactional(readOnly = false)
    @Override
    public Mono<Void> retireTenantById(String tenantId, Instant deleted) {
        // From the row itself: nothing is remembered for an identifier that no organization holds.
        return this.databaseClient
                .sql("""
                        insert into s_tenant.former_tenant (id, deleted)
                        select id, :deleted from s_tenant.tenant where id = :tenant_id
                        on conflict (id) do update set deleted = excluded.deleted
                        """)
                .bind("deleted", deleted)
                .bind("tenant_id", tenantId)
                .then()
                .then(Mono.defer(() -> deleteTenantById(tenantId)));
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<String> findTenantIds() {
        return this.databaseClient
                .sql("select id from s_tenant.tenant")
                .map((row, meta) -> row.get("id", String.class))
                .all();
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<FormerTenant> findFormerTenants() {
        return this.databaseClient
                .sql("select id, deleted from s_tenant.former_tenant")
                .map((row, meta) -> new FormerTenant(row.get("id", String.class), row.get("deleted", Instant.class)))
                .all();
    }

}
