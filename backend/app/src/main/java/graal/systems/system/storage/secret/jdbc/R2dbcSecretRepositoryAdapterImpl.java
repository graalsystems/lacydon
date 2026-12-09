package graal.systems.system.storage.secret.jdbc;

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
import graal.systems.system.StandardErrorCodes;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import graal.systems.core.Secret;
import graal.systems.core.Tenant;
import graal.systems.system.adapter.SecretRepositoryAdapter;
import graal.systems.core.json.JsonUtils;
import io.r2dbc.spi.Row;
import io.r2dbc.spi.RowMetadata;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.CollectionUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.function.BiFunction;

import static org.springframework.r2dbc.core.Parameter.fromOrEmpty;

@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class R2dbcSecretRepositoryAdapterImpl implements SecretRepositoryAdapter {

    public final BiFunction<Row, RowMetadata, Secret> secretMapper = (row, meta) -> {
        Secret secret = new Secret();
        secret.setId(row.get("id", String.class));
        secret.setData(row.get("data", String.class));
        secret.setUpdated(row.get("updated", Instant.class));
        secret.setCreated(row.get("created", Instant.class));
        secret.setName(row.get("name", String.class));
        secret.setDescription(row.get("description", String.class));
        secret.setMetadata(JsonUtils.parseJson(getObjectMapper(), row.get("metadata", String.class), new TypeReference<>() {
        }));
        secret.setLabels(JsonUtils.parseJson(getObjectMapper(), row.get("labels", String.class), new TypeReference<>() {
        }));
        return secret;
    };

    private final DatabaseClient databaseClient;
    @Getter
    private final ObjectMapper objectMapper;

    @Override
    public Mono<Secret> updateSecret(Tenant tenant, Secret secret) {
        return this.databaseClient
                .sql("""
                        update s_system.secret set 
                        name = :name,
                        description = :description, 
                        metadata = :metadata,
                        labels = :labels,
                        data = coalesce(:data, data),
                        updated = :updated
                        where tenant_id = :tenant_id and id = :id
                        """)
                // La valeur (déjà SCELLÉE par SecretManager) n'est écrite que si le PATCH la remplace ; absente,
                // l'ancienne reste. Avant, `data` n'était jamais écrite : « replace /data » rendait 200 sans
                // rien changer, et une rotation après une fuite laissait l'ancienne valeur active (2026-10-05).
                .bind("data", fromOrEmpty(secret.getData(), String.class))
                .bind("id", secret.getId())
                .bind("tenant_id", tenant.getId())
                .bind("name", secret.getName())
                .bind("description", fromOrEmpty(secret.getDescription(), String.class))
                .bind("updated", secret.getUpdated())
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, secret.getMetadata(), new TypeReference<>() {
                }), String.class))
                .bind("labels", fromOrEmpty(JsonUtils.toJson(this.objectMapper, secret.getLabels(), new TypeReference<>() {
                }), String.class))
                .fetch().rowsUpdated()
                // Dette 29 : zéro ligne écrite = la ressource n'est plus là (ou hors périmètre) → 404, pas 200.
                .flatMap(NothingWrittenException.atLeastOne(secret, () -> StandardErrorCodes.SECRET_NOT_FOUND.getError(secret.getId())))
                ;
    }

    @Override
    public Mono<Boolean> replaceData(Tenant tenant, String id, String expected, String replacement) {
        return this.databaseClient
                .sql("update s_system.secret set data = :replacement where tenant_id = :tenant_id and id = :id and data = :expected")
                .bind("replacement", replacement)
                .bind("tenant_id", tenant.getId())
                .bind("id", id)
                .bind("expected", expected)
                .fetch().rowsUpdated()
                .map(n -> n > 0);
    }

    @Override
    public Mono<long[]> countData(Tenant tenant, String prefix) {
        return this.databaseClient
                .sql("""
                        select count(*) filter (where starts_with(data, :prefix)) as with_prefix,
                               count(*) filter (where data is not null and not starts_with(data, :prefix)) as others
                        from s_system.secret where tenant_id = :tenant_id
                        """)
                .bind("prefix", prefix)
                .bind("tenant_id", tenant.getId())
                .map((row, meta) -> new long[]{
                        row.get("with_prefix", Long.class) == null ? 0 : row.get("with_prefix", Long.class),
                        row.get("others", Long.class) == null ? 0 : row.get("others", Long.class)})
                .one()
                .defaultIfEmpty(new long[]{0, 0});
    }

    @Override
    public Mono<Secret> createSecret(Tenant tenant, Secret secret) {
        return this.databaseClient
                .sql("""
                        insert into s_system.secret (
                            id, 
                            tenant_id, 
                            created, 
                            name, 
                            description, 
                            metadata,
                            "data",
                            updated,
                            labels
                        ) values (
                            :id, 
                            :tenant_id, 
                            :created, 
                            :name, 
                            :description, 
                            :metadata,
                            :data,
                            :updated,
                            :labels
                        )
                        """)
                .bind("id", secret.getId())
                .bind("tenant_id", tenant.getId())
                .bind("created", secret.getCreated())
                .bind("name", secret.getName())
                .bind("description", fromOrEmpty(secret.getDescription(), String.class))
                .bind("data", secret.getData())
                .bind("updated", secret.getUpdated())
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, secret.getMetadata(), new TypeReference<>() {
                }), String.class))
                .bind("labels", fromOrEmpty(JsonUtils.toJson(this.objectMapper, secret.getLabels(), new TypeReference<>() {
                }), String.class))
                .then()
                .thenReturn(secret);
    }

    @Override
    public Mono<Void> deleteSecret(Tenant tenant, Secret secret) {
        return this.databaseClient
                .sql("delete from s_system.secret where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("id", secret.getId())
                .fetch().rowsUpdated()
                // Dette 29 : zéro ligne supprimée = rien n'a eu lieu → 404, pas 202.
                .flatMap(NothingWrittenException.atLeastOne(() -> StandardErrorCodes.SECRET_NOT_FOUND.getError(secret.getId())));
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<Secret> findSecrets(Tenant tenant) {
        String sql = "select * from s_system.secret where tenant_id = :tenant_id";
        return this.databaseClient
                .sql(sql)
                .bind("tenant_id", tenant.getId())
                .map(this.secretMapper)
                .all();
    }

    @Transactional(readOnly = true)
    public Mono<Secret> findSecretById(Tenant tenant, String id) {
        return this.databaseClient
                .sql("select * from s_system.secret where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("id", id)
                .map(this.secretMapper)
                .one();
    }

    @Override
    public Flux<Secret> findSecretsByIds(Tenant tenant, List<String> ids) {
        if (CollectionUtils.isEmpty(ids)) {
            return Flux.empty();
        }
        return this.databaseClient
                .sql("select * from s_system.secret where tenant_id = :tenant_id and id in (:ids)")
                .bind("tenant_id", tenant.getId())
                .bind("ids", ids)
                .map(this.secretMapper)
                .all();
    }
}
