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
 * Scelle au démarrage les métadonnées SECRÈTES d'infrastructure écrites EN CLAIR avant le 2026-10-30
 * ({@link InfrastructureMetadataSecrets} ; en premier lieu {@code custom-blob-storage-access-secret} et
 * {@code -access-id} de l'infrastructure {@code default}, posés par le changelog {@code job-updates-1.0} depuis
 * {@code S3_SECRET_ACCESS_KEY}). Même patron que {@code IdentityProviderSecretSealing} : idempotent (une valeur
 * scellée n'est pas touchée), écriture CONDITIONNELLE ({@code where metadata = :old} — deux répliques qui
 * démarrent ensemble ne scellent pas deux fois, une écriture concurrente n'est pas écrasée), journal de COMPTES
 * seulement, jamais une valeur ni un nom de clé. Sans coffre (module coupé), ne fait rien.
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
                        log.info("Infrastructures dont les métadonnées secrètes ont été scellées au démarrage : {}", count);
                    }
                },
                error -> log.error("Scellement des métadonnées secrètes d'infrastructure interrompu ({})",
                        error.getClass().getSimpleName()));
    }

    /**
     * Scelle les métadonnées secrètes encore en clair ; rend le nombre de LIGNES réécrites. Deux tables : les
     * infrastructures (#484) et, depuis le 2026-10-31, la configuration d'un locataire sur une infrastructure
     * ({@code s_system.infrastructure_tenant_configuration}, même colonne JSON libre, même règle de nom).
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
                        log.error("Métadonnées de {} {} illisibles, non scellées ({})", table, r[0], e.getClass().getSimpleName());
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

    /** Le JSON réécrit, ou {@code null} si aucune clé secrète n'est en clair. */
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
