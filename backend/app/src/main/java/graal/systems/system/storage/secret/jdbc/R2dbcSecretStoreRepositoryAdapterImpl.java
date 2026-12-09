package graal.systems.system.storage.secret.jdbc;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.SecretStoreSettings;
import graal.systems.system.adapter.SecretStoreRepositoryAdapter;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.Map;

import static org.springframework.r2dbc.core.Parameter.fromOrEmpty;

/**
 * {@code s_system.secret_store} (ADR 0095) : une ligne par locataire ; {@code id} = l'identifiant du locataire (la
 * rotation de la racine lit {@code id, tenant_id}). La colonne {@code credentials} porte la valeur SCELLÉE telle que
 * le domaine la donne : ce dépôt ne voit jamais un identifiant en clair.
 */
@Service
public class R2dbcSecretStoreRepositoryAdapterImpl implements SecretStoreRepositoryAdapter {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<Map<String, String>> MAP = new TypeReference<>() {
    };

    private final DatabaseClient databaseClient;

    public R2dbcSecretStoreRepositoryAdapterImpl(DatabaseClient databaseClient) {
        this.databaseClient = databaseClient;
    }

    @Override
    public Mono<SecretStoreSettings> findByTenant(String tenantId) {
        return this.databaseClient
                .sql("select tenant_id, provider, writes, parameters, credentials, created, updated from s_system.secret_store where tenant_id = :tenant_id")
                .bind("tenant_id", tenantId)
                .map((row, meta) -> new SecretStoreSettings(
                        row.get("tenant_id", String.class),
                        row.get("provider", String.class),
                        row.get("writes", String.class),
                        parse(row.get("parameters", String.class)),
                        row.get("credentials", String.class),
                        row.get("created", Instant.class),
                        row.get("updated", Instant.class)))
                .one();
    }

    @Override
    public Mono<SecretStoreSettings> save(SecretStoreSettings s) {
        return this.databaseClient
                .sql("""
                        insert into s_system.secret_store (id, tenant_id, provider, writes, parameters, credentials, created, updated)
                        values (:tenant_id, :tenant_id, :provider, :writes, :parameters, :credentials, :created, :updated)
                        on conflict (id) do update set
                            provider = excluded.provider,
                            writes = excluded.writes,
                            parameters = excluded.parameters,
                            credentials = excluded.credentials,
                            updated = excluded.updated
                        """)
                .bind("tenant_id", s.tenantId())
                .bind("provider", s.provider())
                .bind("writes", s.writes())
                .bind("parameters", JSON.writeValueAsString(s.parameters()))
                .bind("credentials", fromOrEmpty(s.sealedCredentials(), String.class))
                .bind("created", s.created())
                .bind("updated", s.updated())
                .then()
                .then(findByTenant(s.tenantId()));
    }

    @Override
    public Mono<Boolean> deleteByTenant(String tenantId) {
        return this.databaseClient
                .sql("delete from s_system.secret_store where tenant_id = :tenant_id")
                .bind("tenant_id", tenantId)
                .fetch().rowsUpdated()
                .map(n -> n > 0);
    }

    private static Map<String, String> parse(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        return JSON.readValue(json, MAP);
    }
}
