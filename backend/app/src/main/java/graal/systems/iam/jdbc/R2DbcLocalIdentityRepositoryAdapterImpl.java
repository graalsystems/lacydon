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
import graal.systems.core.Identity;
import graal.systems.core.Tenant;
import graal.systems.core.json.JsonUtils;
import graal.systems.iam.adapter.LocalIdentityRepositoryAdapter;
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
import java.util.List;
import java.util.UUID;
import java.util.function.BiFunction;

import static org.springframework.r2dbc.core.Parameter.fromOrEmpty;

@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class R2DbcLocalIdentityRepositoryAdapterImpl implements LocalIdentityRepositoryAdapter {

    public final BiFunction<Row, RowMetadata, Identity> identityMapper = (row, meta) -> {
        Identity identity = new Identity();
        identity.setId(row.get("id", String.class));
        identity.setTenantId(row.get("tenant_id", String.class));
        identity.setType(row.get("type", String.class));
        identity.setName(row.get("name", String.class));
        identity.setDescription(row.get("description", String.class));
        identity.setSecret(row.get("secret", String.class));
        identity.setRemoteIdentityId(row.get("remote_identity_id", String.class));
        identity.setUpdated(row.get("updated", Instant.class));
        identity.setCreated(row.get("created", Instant.class));
        identity.setMetadata(JsonUtils.parseJson(getObjectMapper(), row.get("metadata", String.class), new TypeReference<>() {
        }));
        identity.setLocked(row.get("locked", Boolean.class));
        return identity;
    };

    private final DatabaseClient databaseClient;
    @Getter
    private final ObjectMapper objectMapper;

    @Override
    public Mono<Identity> createIdentity(Tenant tenant, Identity identity) {

        return this.databaseClient
                .sql("""
                        insert into s_iam.identity(
                            id,
                            tenant_id,
                            type,
                            name,
                            description,
                            secret,
                            remote_identity_id,
                            created, 
                            updated,
                            metadata,
                            locked
                        ) values (
                            :id,
                            :tenant_id,
                            :type,
                            :name, 
                            :description,
                            :secret,
                            :remote_identity_id,
                            :created, 
                            :updated,
                            :metadata,
                            :locked
                        )
                        """)
                .bind("id", identity.getId())
                .bind("tenant_id", tenant.getId())
                .bind("type", identity.getType())
                .bind("name", identity.getName())
                .bind("description", fromOrEmpty(identity.getDescription(), String.class))
                .bind("secret", fromOrEmpty(identity.getSecret(), String.class))
                .bind("remote_identity_id", fromOrEmpty(identity.getRemoteIdentityId(), String.class))
                .bind("created", identity.getCreated())
                .bind("updated", identity.getUpdated())
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, identity.getMetadata(), new TypeReference<>() {
                }), String.class))
                .bind("locked", identity.isLocked())
                .then()
                .thenReturn(identity);
    }

    @Override
    public Mono<Identity> updateIdentity(Tenant tenant, Identity identity) {
        return this.databaseClient
                .sql("""
                        update s_iam.identity set 
                        type = :type,
                        name = :name,
                        description = :description,
                        secret = :secret,
                        remote_identity_id = :remote_identity_id,
                        updated = :updated,
                        metadata = :metadata,
                        locked = :locked
                        where tenant_id = :tenant_id and id = :id
                        """)
                .bind("id", identity.getId())
                .bind("tenant_id", tenant.getId())
                .bind("type", identity.getType())
                .bind("name", identity.getName())
                .bind("description", identity.getDescription())
                .bind("secret", fromOrEmpty(identity.getSecret(), String.class))
                .bind("remote_identity_id", fromOrEmpty(identity.getRemoteIdentityId(), String.class))
                .bind("updated", identity.getUpdated())
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, identity.getMetadata(), new TypeReference<>() {
                }), String.class))
                .bind("locked", identity.isLocked())
                .fetch().rowsUpdated()
                // Debt 29: zero rows written = the resource is no longer there (or out of scope) → 404, not 200.
                .flatMap(NothingWrittenException.atLeastOne(identity, () -> StandardErrorCodes.IDENTITY_NOT_FOUND.getError(identity.getId())));
    }

    @Override
    public Mono<Void> deleteIdentityById(Tenant tenant, String id) {
        return this.databaseClient
                .sql("delete from s_iam.identity where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("id", id)
                .fetch().rowsUpdated()
                // Debt 29: zero rows deleted = nothing happened → 404, not 202.
                .flatMap(NothingWrittenException.atLeastOne(() -> StandardErrorCodes.IDENTITY_NOT_FOUND.getError(id)));
    }

    @Override
    public Mono<Void> deleteIdentities(Tenant tenant) {
        return this.databaseClient
                .sql("delete from s_iam.identity where tenant_id = :tenant_id ")
                .bind("tenant_id", tenant.getId())
                .then();
    }


    @Transactional(readOnly = true)
    @Override
    public Flux<Identity> findIdentities(Tenant tenant) {
        String sql = "select * from s_iam.identity where tenant_id = :tenant_id";
        return this.databaseClient
                .sql(sql)
                .bind("tenant_id", tenant.getId())
                .map(this.identityMapper)
                .all();
    }

    @Transactional(readOnly = true)
    public Mono<Identity> findIdentityById(Tenant tenant, String id) {
        return this.databaseClient
                .sql("select * from s_iam.identity where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("id", id)
                .map(this.identityMapper)
                .one();
    }

    @Transactional(readOnly = true)
    public Mono<Identity> findIdentityByName(Tenant tenant, String name) {
        return this.databaseClient
                .sql("select * from s_iam.identity where tenant_id = :tenant_id and name = :name")
                .bind("tenant_id", tenant.getId())
                .bind("name", name)
                .map(this.identityMapper)
                .one();
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<Identity> findIdentitiesByIds(Tenant tenant, List<String> ids) {
        if (ids == null || ids.isEmpty()) {
            return Flux.empty();
        }
        return this.databaseClient
                .sql("select * from s_iam.identity where tenant_id = :tenant_id and id = any(:ids)")
                .bind("tenant_id", tenant.getId())
                .bind("ids", ids.toArray(String[]::new))
                .map(this.identityMapper)
                .all();
    }
}
