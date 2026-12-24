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
 * Seals at startup the identity provider client secrets written IN CLEAR TEXT before
 * 2026-10-04 (ADR 0015). Idempotent: an already sealed value is not touched, and each row is only
 * rewritten if it still carries the value read ({@code where client_secret = :old}) — two replicas
 * starting together do not seal twice, and a concurrent write is not overwritten.
 * Logs only COUNTS, never a value. Without a vault (module turned off), does nothing.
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
                        log.info("Identity provider client secrets sealed at startup: {}", count);
                    }
                },
                error -> log.error("Sealing of identity provider client secrets interrupted ({})",
                        error.getClass().getSimpleName()));
    }

    /** Seals the secrets still in clear text; returns the number of rows rewritten. */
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
