package graal.systems.system.storage.job.jdbc;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.SecretMetadataKeys;
import graal.systems.core.adapter.TenantSecretStore;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.function.BinaryOperator;

/**
 * Seals at startup the SECRET infrastructure metadata written IN PLAINTEXT before 2026-10-30
 * ({@link InfrastructureMetadataSecrets}; primarily {@code custom-blob-storage-access-secret} and
 * {@code -access-id} of the {@code default} infrastructure, set by the {@code job-updates-1.0} changelog from
 * {@code S3_SECRET_ACCESS_KEY}). Same pattern as {@code IdentityProviderSecretSealing}: idempotent (a sealed
 * value is not touched), CONDITIONAL write ({@code where metadata = :old} — two replicas that
 * start together do not seal twice, a concurrent write is not overwritten), log of COUNTS
 * only, never a value or a key name. Without a vault (module turned off), does nothing.
 */
@Slf4j
@Component
public class InfrastructureMetadataSealing {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final DatabaseClient databaseClient;
    private final ObjectProvider<TenantSecretStore> tenantSecretStoreProvider;

    public InfrastructureMetadataSealing(DatabaseClient databaseClient, ObjectProvider<TenantSecretStore> tenantSecretStoreProvider) {
        this.databaseClient = databaseClient;
        this.tenantSecretStoreProvider = tenantSecretStoreProvider;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void sealOnStartup() {
        sealPlaintextSecrets().subscribe(
                count -> {
                    if (count > 0) {
                        log.info("Infrastructures whose secret metadata was sealed at startup: {}", count);
                    }
                },
                error -> log.error("Sealing of the secret infrastructure metadata interrupted ({})",
                        error.getClass().getSimpleName()));
    }

    /**
     * Seals the secret metadata still in plaintext; returns the number of ROWS rewritten. Two tables: the
     * infrastructures (#484) and, since 2026-10-31, a tenant's configuration on an infrastructure
     * ({@code s_system.infrastructure_tenant_configuration}, same free JSON column, same naming rule).
     */
    public Mono<Long> sealPlaintextSecrets() {
        TenantSecretStore store = this.tenantSecretStoreProvider.getIfAvailable();
        if (store == null) {
            return Mono.just(0L);
        }
        return Flux.concat(
                        sealTable(store, "s_system.infrastructure", InfrastructureMetadataSecrets::key),
                        sealTable(store, "s_system.infrastructure_tenant_configuration", InfrastructureMetadataSecrets::tenantConfigurationKey))
                .reduce(0L, Long::sum);
    }

    private Mono<Long> sealTable(TenantSecretStore store, String table, BinaryOperator<String> keyOf) {
        return this.databaseClient
                .sql("select id, tenant_id, metadata from " + table + " where metadata is not null and metadata <> ''")
                .map((row, meta) -> new String[]{row.get("id", String.class), row.get("tenant_id", String.class), row.get("metadata", String.class)})
                .all()
                .concatMap(r -> {
                    String sealed;
                    try {
                        sealed = sealed(store, r[0], r[1], r[2], keyOf);
                    } catch (RuntimeException e) {
                        log.error("Metadata of {} {} unreadable, not sealed ({})", table, r[0], e.getClass().getSimpleName());
                        return Mono.just(0L);
                    }
                    if (sealed == null) {
                        return Mono.just(0L);
                    }
                    return this.databaseClient
                            .sql("update " + table + " set metadata = :sealed where id = :id and metadata = :old")
                            .bind("sealed", sealed)
                            .bind("id", r[0])
                            .bind("old", r[2])
                            .fetch()
                            .rowsUpdated();
                })
                .reduce(0L, Long::sum)
                .switchIfEmpty(Mono.just(0L));
    }

    static String sealed(TenantSecretStore store, String id, String tenantId, String metadata) {
        return sealed(store, id, tenantId, metadata, InfrastructureMetadataSecrets::key);
    }

    /** The rewritten JSON, or {@code null} if no secret key is in plaintext. */
    static String sealed(TenantSecretStore store, String id, String tenantId, String metadata, BinaryOperator<String> keyOf) {
        JsonNode node = JSON.readTree(metadata);
        if (!(node instanceof ObjectNode object)) {
            return null;
        }
        boolean changed = false;
        for (String field : new ArrayList<>(object.propertyNames())) {
            JsonNode value = object.get(field);
            if (!SecretMetadataKeys.isSecretByName(field) || value == null || !value.isString()
                    || value.asString().isBlank() || store.isSealed(value.asString())) {
                continue;
            }
            object.put(field, store.seal(InfrastructureMetadataSecrets.sealingTenant(tenantId),
                    keyOf.apply(id, field), value.asString()));
            changed = true;
        }
        return changed ? JSON.writeValueAsString(object) : null;
    }
}
