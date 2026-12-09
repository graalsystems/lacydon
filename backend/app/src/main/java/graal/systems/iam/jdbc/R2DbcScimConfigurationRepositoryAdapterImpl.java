package graal.systems.iam.jdbc;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.iam.ScimConfiguration;
import graal.systems.iam.adapter.ScimConfigurationRepositoryAdapter;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;

import static org.springframework.r2dbc.core.Parameter.fromOrEmpty;

/** {@code s_iam.scim_configuration} (ADR 0121) : une ligne par locataire, l'empreinte du jeton, jamais le jeton. */
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class R2DbcScimConfigurationRepositoryAdapterImpl implements ScimConfigurationRepositoryAdapter {

    /** Au plus une écriture de {@code last_used} par minute et par locataire. */
    static final Duration TOUCH_EVERY = Duration.ofMinutes(1);

    private final DatabaseClient databaseClient;

    @Override
    public Mono<ScimConfiguration> findConfiguration(String tenantId) {
        return this.databaseClient
                .sql("""
                        select tenant_id, token_hash, token_last4, identity_provider_id, created, updated, token_rotated, last_used
                        from s_iam.scim_configuration where tenant_id = :tenant_id
                        """)
                .bind("tenant_id", tenantId)
                .map((row, meta) -> new ScimConfiguration(
                        row.get("tenant_id", String.class),
                        row.get("token_hash", String.class),
                        row.get("token_last4", String.class),
                        row.get("identity_provider_id", String.class),
                        row.get("created", Instant.class),
                        row.get("updated", Instant.class),
                        row.get("token_rotated", Instant.class),
                        row.get("last_used", Instant.class)))
                .one();
    }

    @Override
    public Mono<ScimConfiguration> saveConfiguration(ScimConfiguration configuration) {
        return this.databaseClient
                .sql("""
                        insert into s_iam.scim_configuration(tenant_id, token_hash, token_last4, identity_provider_id, created, updated, token_rotated, last_used)
                        values (:tenant_id, :token_hash, :token_last4, :identity_provider_id, :created, :updated, :token_rotated, :last_used)
                        on conflict (tenant_id) do update set
                            token_hash = excluded.token_hash,
                            token_last4 = excluded.token_last4,
                            identity_provider_id = excluded.identity_provider_id,
                            updated = excluded.updated,
                            token_rotated = excluded.token_rotated,
                            last_used = excluded.last_used
                        """)
                .bind("tenant_id", configuration.tenantId())
                .bind("token_hash", fromOrEmpty(configuration.tokenHash(), String.class))
                .bind("token_last4", fromOrEmpty(configuration.tokenLast4(), String.class))
                .bind("identity_provider_id", fromOrEmpty(configuration.identityProviderId(), String.class))
                .bind("created", configuration.created())
                .bind("updated", configuration.updated())
                .bind("token_rotated", fromOrEmpty(configuration.tokenRotated(), Instant.class))
                .bind("last_used", fromOrEmpty(configuration.lastUsed(), Instant.class))
                .then()
                .thenReturn(configuration);
    }

    @Override
    public Mono<Boolean> deleteConfiguration(String tenantId) {
        return this.databaseClient
                .sql("delete from s_iam.scim_configuration where tenant_id = :tenant_id")
                .bind("tenant_id", tenantId)
                .fetch().rowsUpdated()
                .map(count -> count > 0);
    }

    @Override
    public Mono<Void> touch(String tenantId, Instant now) {
        return this.databaseClient
                .sql("""
                        update s_iam.scim_configuration set last_used = :now
                        where tenant_id = :tenant_id and (last_used is null or last_used < :before)
                        """)
                .bind("tenant_id", tenantId)
                .bind("now", now)
                .bind("before", now.minus(TOUCH_EVERY))
                .then();
    }
}
