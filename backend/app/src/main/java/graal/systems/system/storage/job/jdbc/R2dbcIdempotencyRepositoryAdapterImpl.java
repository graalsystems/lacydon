package graal.systems.system.storage.job.jdbc;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.IdempotentCreation.Claim;
import graal.systems.system.adapter.IdempotencyRepositoryAdapter;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.time.Instant;

/**
 * {@code s_system.idempotency_key} (changelog {@code job-updates-2026-12-05-idempotency-key}). La clé primaire
 * (locataire, appelant, opération, clé) fait l'exclusion mutuelle : {@code on conflict do nothing} laisse une seule
 * requête réserver, les autres lisent.
 */
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class R2dbcIdempotencyRepositoryAdapterImpl implements IdempotencyRepositoryAdapter {

    private final DatabaseClient databaseClient;

    @Override
    public Mono<Boolean> claim(Claim claim) {
        return this.databaseClient
                .sql("""
                        insert into s_system.idempotency_key
                            (tenant_id, principal_id, operation, idempotency_key, fingerprint, resource_id, created)
                        values (:tenant_id, :principal_id, :operation, :key, :fingerprint, :resource_id, :created)
                        on conflict (tenant_id, principal_id, operation, idempotency_key) do nothing
                        """)
                .bind("tenant_id", claim.tenantId())
                .bind("principal_id", claim.principalId())
                .bind("operation", claim.operation())
                .bind("key", claim.key())
                .bind("fingerprint", claim.fingerprint())
                .bind("resource_id", claim.resourceId())
                .bind("created", claim.created())
                .fetch().rowsUpdated()
                .map(rows -> rows > 0);
    }

    @Override
    public Mono<Claim> find(String tenantId, String principalId, String operation, String key) {
        return this.databaseClient
                .sql("""
                        select tenant_id, principal_id, operation, idempotency_key, fingerprint, resource_id, created
                        from s_system.idempotency_key
                        where tenant_id = :tenant_id and principal_id = :principal_id
                          and operation = :operation and idempotency_key = :key
                        """)
                .bind("tenant_id", tenantId)
                .bind("principal_id", principalId)
                .bind("operation", operation)
                .bind("key", key)
                .map((row, meta) -> new Claim(
                        row.get("tenant_id", String.class),
                        row.get("principal_id", String.class),
                        row.get("operation", String.class),
                        row.get("idempotency_key", String.class),
                        row.get("fingerprint", String.class),
                        row.get("resource_id", String.class),
                        row.get("created", Instant.class)))
                .one();
    }

    @Override
    public Mono<Boolean> reclaim(Claim stale, String newResourceId, Instant now) {
        return this.databaseClient
                .sql("""
                        update s_system.idempotency_key set resource_id = :new_resource_id, created = :now
                        where tenant_id = :tenant_id and principal_id = :principal_id
                          and operation = :operation and idempotency_key = :key
                          and resource_id = :old_resource_id
                        """)
                .bind("new_resource_id", newResourceId)
                .bind("now", now)
                .bind("tenant_id", stale.tenantId())
                .bind("principal_id", stale.principalId())
                .bind("operation", stale.operation())
                .bind("key", stale.key())
                .bind("old_resource_id", stale.resourceId())
                .fetch().rowsUpdated()
                .map(rows -> rows > 0);
    }

    @Override
    public Mono<Void> release(Claim claim) {
        return this.databaseClient
                .sql("""
                        delete from s_system.idempotency_key
                        where tenant_id = :tenant_id and principal_id = :principal_id
                          and operation = :operation and idempotency_key = :key and resource_id = :resource_id
                        """)
                .bind("tenant_id", claim.tenantId())
                .bind("principal_id", claim.principalId())
                .bind("operation", claim.operation())
                .bind("key", claim.key())
                .bind("resource_id", claim.resourceId())
                .fetch().rowsUpdated()
                .then();
    }

    @Override
    public Mono<Long> purgeBefore(String tenantId, Instant cutoff) {
        return this.databaseClient
                .sql("delete from s_system.idempotency_key where tenant_id = :tenant_id and created < :cutoff")
                .bind("tenant_id", tenantId)
                .bind("cutoff", cutoff)
                .fetch().rowsUpdated();
    }
}
