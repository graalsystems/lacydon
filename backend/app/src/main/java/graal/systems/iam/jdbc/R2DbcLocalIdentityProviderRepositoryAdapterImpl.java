package graal.systems.iam.jdbc;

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

import graal.systems.core.NothingWrittenException;
import graal.systems.iam.StandardErrorCodes;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import graal.systems.core.Tenant;
import graal.systems.core.json.JsonUtils;
import graal.systems.iam.IdentityProvider;
import graal.systems.iam.adapter.LocalIdentityProviderRepositoryAdapter;
import io.r2dbc.spi.Row;
import io.r2dbc.spi.RowMetadata;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.UUID;
import java.util.function.BiFunction;

import static org.springframework.r2dbc.core.Parameter.fromOrEmpty;

@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class R2DbcLocalIdentityProviderRepositoryAdapterImpl implements LocalIdentityProviderRepositoryAdapter {

    public final BiFunction<Row, RowMetadata, IdentityProvider> identityProviderMapper = (row, meta) -> {
        IdentityProvider identityProvider = new IdentityProvider();
        identityProvider.setId(row.get("id", String.class));
        identityProvider.setTenantId(row.get("tenant_id", String.class));
        identityProvider.setType(row.get("type", String.class));
        identityProvider.setName(row.get("name", String.class));
        identityProvider.setDescription(row.get("description", String.class));
        identityProvider.setClientId(row.get("client_id", String.class));
        identityProvider.setClientSecret(openSecret(row.get("tenant_id", String.class), row.get("id", String.class), row.get("client_secret", String.class)));
        identityProvider.setUpdated(row.get("updated", Instant.class));
        identityProvider.setCreated(row.get("created", Instant.class));
        identityProvider.setMetadata(JsonUtils.parseJson(getObjectMapper(), row.get("metadata", String.class), new TypeReference<>() {
        }));
        return identityProvider;
    };

    private final DatabaseClient databaseClient;
    @Getter
    private final ObjectMapper objectMapper;
    /** Le coffre des locataires (ADR 0015) ; absent si son module est coupé : le secret reste alors en clair. */
    private final org.springframework.beans.factory.ObjectProvider<graal.systems.core.adapter.TenantSecretStore> tenantSecretStoreProvider;

    // ┌─ LE SECRET CLIENT D'UN FOURNISSEUR D'IDENTITÉ EST SCELLÉ (2026-10-04, ADR 0015) ────────────────┐
    // │ Il était stocké EN CLAIR. Scellé à l'écriture, ouvert à la lecture ; une ligne d'avant se lit   │
    // │ telle quelle, et IdentityProviderSecretSealing la scelle au démarrage.                          │
    // └─────────────────────────────────────────────────────────────────────────────────────────────────┘
    static String secretKey(String identityProviderId) {
        return "identity-provider:" + identityProviderId + ":client_secret";
    }

    private static Tenant tenantOf(String tenantId) {
        Tenant tenant = new Tenant();
        tenant.setId(tenantId);
        return tenant;
    }

    private String sealSecret(String tenantId, String identityProviderId, String clear) {
        return sealSecret(this.tenantSecretStoreProvider.getIfAvailable(), tenantId, identityProviderId, clear);
    }

    /** Scelle {@code clear} si un coffre est là et que la valeur ne l'est pas déjà (utilisé aussi au démarrage). */
    static String sealSecret(graal.systems.core.adapter.TenantSecretStore store, String tenantId, String identityProviderId, String clear) {
        if (clear == null || store == null || store.isSealed(clear)) {
            return clear;
        }
        return store.seal(tenantOf(tenantId), secretKey(identityProviderId), clear);
    }

    private String openSecret(String tenantId, String identityProviderId, String stored) {
        graal.systems.core.adapter.TenantSecretStore store = this.tenantSecretStoreProvider.getIfAvailable();
        if (stored == null || store == null || !store.isSealed(stored)) {
            return stored;
        }
        return store.open(tenantOf(tenantId), secretKey(identityProviderId), stored);
    }

    @Override
    public Mono<IdentityProvider> createIdentityProvider(Tenant tenant, IdentityProvider identityProvider) {
        return this.databaseClient
                .sql("""
                        insert into s_iam.identity_provider(
                            id,
                            tenant_id,
                            type,
                            name,
                            description,
                            client_id,
                            client_secret,
                            created, 
                            updated,
                            metadata
                        ) values (
                            :id,
                            :tenant_id,
                            :type,
                            :name, 
                            :description,
                            :client_id,
                            :client_secret,
                            :created, 
                            :updated,
                            :metadata
                        )
                        """)
                .bind("id", identityProvider.getId())
                .bind("tenant_id", tenant.getId())
                .bind("type", identityProvider.getType())
                .bind("name", identityProvider.getName())
                .bind("description", fromOrEmpty(identityProvider.getDescription(), String.class))
                .bind("client_id", fromOrEmpty(identityProvider.getClientId(), String.class))
                .bind("client_secret", fromOrEmpty(sealSecret(tenant.getId(), identityProvider.getId(), identityProvider.getClientSecret()), String.class))
                .bind("created", identityProvider.getCreated())
                .bind("updated", identityProvider.getUpdated())
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, identityProvider.getMetadata(), new TypeReference<>() {
                }), String.class))
                .then()
                .thenReturn(identityProvider);
    }

    @Override
    public Mono<IdentityProvider> updateIdentityProvider(Tenant tenant, IdentityProvider identityProvider) {
        return this.databaseClient
                .sql("""
                        update s_iam.identity_provider set 
                        type = :type,
                        name = :name,
                        description = :description,
                        client_id = :client_id,
                        client_secret = :client_secret,
                        updated = :updated,
                        metadata = :metadata
                        where tenant_id = :tenant_id and id = :id
                        """)
                .bind("id", identityProvider.getId())
                .bind("tenant_id", tenant.getId())
                .bind("type", identityProvider.getType())
                .bind("name", identityProvider.getName())
                .bind("description", fromOrEmpty(identityProvider.getDescription(), String.class))
                .bind("client_id", fromOrEmpty(identityProvider.getClientId(), String.class))
                .bind("client_secret", fromOrEmpty(sealSecret(tenant.getId(), identityProvider.getId(), identityProvider.getClientSecret()), String.class))
                .bind("updated", identityProvider.getUpdated())
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, identityProvider.getMetadata(), new TypeReference<>() {
                }), String.class))
                .fetch().rowsUpdated()
                // Dette 29 : zéro ligne écrite = la ressource n'est plus là (ou hors périmètre) → 404, pas 200.
                .flatMap(NothingWrittenException.atLeastOne(identityProvider, () -> StandardErrorCodes.IDENTITY_PROVIDER_NOT_FOUND.getError(identityProvider.getId())));
    }

    @Override
    public Mono<Void> deleteIdentityProviderById(Tenant tenant, String id) {
        return this.databaseClient
                .sql("delete from s_iam.identity_provider where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("id", id)
                .fetch().rowsUpdated()
                // Dette 29 : zéro ligne supprimée = rien n'a eu lieu → 404, pas 202.
                .flatMap(NothingWrittenException.atLeastOne(() -> StandardErrorCodes.IDENTITY_PROVIDER_NOT_FOUND.getError(id)));
    }

    @Override
    public Mono<Void> deleteIdentityProvider(Tenant tenant) {
        return this.databaseClient
                .sql("delete from s_iam.identity_provider where tenant_id = :tenant_id ")
                .bind("tenant_id", tenant.getId())
                .then();
    }


    @Transactional(readOnly = true)
    @Override
    public Flux<IdentityProvider> findIdentityProviders(Tenant tenant) {
        String sql = "select * from s_iam.identity_provider where tenant_id = :tenant_id";
        return this.databaseClient
                .sql(sql)
                .bind("tenant_id", tenant.getId())
                .map(this.identityProviderMapper)
                .all();
    }

    @Transactional(readOnly = true)
    public Mono<IdentityProvider> findIdentityProviderById(Tenant tenant, String id) {
        return this.databaseClient
                .sql("select * from s_iam.identity_provider where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("id", id)
                .map(this.identityProviderMapper)
                .one();
    }
}
