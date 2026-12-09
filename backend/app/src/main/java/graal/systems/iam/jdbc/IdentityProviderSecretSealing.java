package graal.systems.iam.jdbc;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.adapter.TenantSecretStore;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

/**
 * Scelle au démarrage les secrets clients de fournisseurs d'identité écrits EN CLAIR avant le
 * 2026-10-04 (ADR 0015). Idempotent : une valeur déjà scellée n'est pas touchée, et chaque ligne n'est
 * réécrite que si elle porte encore la valeur lue ({@code where client_secret = :old}) — deux répliques
 * qui démarrent ensemble ne scellent pas deux fois, et une écriture concurrente n'est pas écrasée.
 * Ne journalise que des COMPTES, jamais une valeur. Sans coffre (module coupé), ne fait rien.
 */
@Slf4j
@Component
public class IdentityProviderSecretSealing {

    private final DatabaseClient databaseClient;
    private final ObjectProvider<TenantSecretStore> tenantSecretStoreProvider;

    public IdentityProviderSecretSealing(DatabaseClient databaseClient, ObjectProvider<TenantSecretStore> tenantSecretStoreProvider) {
        this.databaseClient = databaseClient;
        this.tenantSecretStoreProvider = tenantSecretStoreProvider;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void sealOnStartup() {
        sealPlaintextSecrets().subscribe(
                count -> {
                    if (count > 0) {
                        log.info("Secrets clients de fournisseurs d'identité scellés au démarrage : {}", count);
                    }
                },
                error -> log.error("Scellement des secrets clients de fournisseurs d'identité interrompu ({})",
                        error.getClass().getSimpleName()));
    }

    /** Scelle les secrets encore en clair ; rend le nombre de lignes réécrites. */
    public Mono<Long> sealPlaintextSecrets() {
        TenantSecretStore store = this.tenantSecretStoreProvider.getIfAvailable();
        if (store == null) {
            return Mono.just(0L);
        }
        return this.databaseClient
                .sql("select id, tenant_id, client_secret from s_iam.identity_provider where client_secret is not null")
                .map((row, meta) -> new String[]{row.get("id", String.class), row.get("tenant_id", String.class), row.get("client_secret", String.class)})
                .all()
                .filter(r -> !store.isSealed(r[2]))
                .concatMap(r -> this.databaseClient
                        .sql("update s_iam.identity_provider set client_secret = :sealed where id = :id and client_secret = :old")
                        .bind("sealed", R2DbcLocalIdentityProviderRepositoryAdapterImpl.sealSecret(store, r[1], r[0], r[2]))
                        .bind("id", r[0])
                        .bind("old", r[2])
                        .fetch()
                        .rowsUpdated())
                .reduce(0L, Long::sum)
                .switchIfEmpty(Mono.just(0L));
    }
}
