package graal.systems.system.storage.job.jdbc;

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

import graal.systems.system.Quota;
import graal.systems.core.Tenant;
import graal.systems.system.adapter.QuotaRepositoryAdapter;
import io.r2dbc.spi.Row;
import io.r2dbc.spi.RowMetadata;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.UUID;
import java.util.function.BiFunction;

import static org.springframework.r2dbc.core.Parameter.fromOrEmpty;

@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class R2dbcQuotaRepositoryAdapterImpl implements QuotaRepositoryAdapter {

    public final BiFunction<Row, RowMetadata, Quota> quotaMapper = (row, meta) -> {
        Quota quota = new Quota();
        quota.setId(row.get("id", String.class));
        quota.setTenantId(row.get("tenant_id", String.class));
        quota.setKey(row.get("key", String.class));
        quota.setLevel(row.get("level", String.class));
        quota.setScope(row.get("scope", String.class));
        quota.setName(row.get("name", String.class));
        quota.setDescription(row.get("description", String.class));
        quota.setSku(row.get("sku", String.class));
        quota.setLimit(row.get("limit", Integer.class));
        return quota;
    };

    private final DatabaseClient databaseClient;

    @Override
    public Mono<Quota> createQuota(Tenant tenant, Quota quota) {
        quota.setId(UUID.randomUUID().toString());
        return this.databaseClient
                .sql("""
                        insert into s_system.quota(
                            id, 
                            tenant_id,
                            key,
                            level,
                            scope,
                            name,
                            description,
                            sku,
                            "limit"
                            
                        ) values (
                            :id, 
                            :tenant_id, 
                            :key,
                            :level,
                            :scope,
                            :name,
                            :description,
                            :sku, 
                            :limit
                        )
                        """)
                .bind("id", quota.getId())
                .bind("tenant_id", tenant.getId())
                .bind("key", quota.getKey())
                .bind("level", quota.getLevel())
                .bind("scope", quota.getScope())
                .bind("name", fromOrEmpty(quota.getName(), String.class))
                .bind("description", fromOrEmpty(quota.getDescription(), String.class))
                .bind("sku", fromOrEmpty(quota.getSku(), String.class))
                .bind("limit", quota.getLimit())
                .then()
                .thenReturn(quota);
    }

    @Override
    public Mono<Void> deleteQuotaById(Tenant tenant, String id) {
        return this.databaseClient
                .sql("delete from s_system.quota where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("id", id)
                .then();
    }

    @Override
    public Mono<Void> deleteQuotas(Tenant tenant) {
        return this.databaseClient
                .sql("delete from s_system.quota where tenant_id = :tenant_id ")
                .bind("tenant_id", tenant.getId())
                .then();
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<Quota> findQuotas(Tenant tenant) {
        String sql = "select * from s_system.quota where " +
                "(scope = 'default' or (scope = 'sku' and sku = :sku) or (scope = 'tenant' and tenant_id = :tenant_id))";
        return this.databaseClient
                .sql(sql)
                .bind("tenant_id", tenant.getId())
                .bind("sku", fromOrEmpty(tenant.getSku(), String.class))
                .map(this.quotaMapper)
                .all();
    }

    @Transactional(readOnly = true)
    @Override
    public Mono<Quota> findQuotaById(Tenant tenant, String id) {
        return this.databaseClient
                .sql("select * from s_system.quota where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("id", id)
                .map(this.quotaMapper)
                .one();
    }


    @Transactional(readOnly = true)
    @Override
    public Flux<Quota> findQuotaByKey(Tenant tenant, String key) {
        return this.databaseClient
                .sql("select * from s_system.quota where key = :key and " +
                        "(scope = 'default' or (scope = 'sku' and sku = :sku) or (scope = 'tenant' and tenant_id = :tenant_id))")
                .bind("tenant_id", tenant.getId())
                .bind("sku", fromOrEmpty(tenant.getSku(), String.class))
                .bind("key", key)
                .map(this.quotaMapper)
                .all();
    }

    /**
     * Classe du verrou consultatif des plafonds d'un locataire (D6, « QLIM ») : distincte de celle des lancements de
     * run ({@code R2dbcJobRepositoryAdapterImpl.RUN_LAUNCH_LOCK_CLASS}, « QUOT »), pour ne jamais attendre un lancement.
     */
    static final int TENANT_QUOTA_LOCK_CLASS = 0x514C494D;

    @Transactional
    @Override
    public Mono<Quota> replaceTenantQuota(Tenant tenant, Quota quota) {
        Mono<Void> lock = "PostgreSQL".equalsIgnoreCase(this.databaseClient.getConnectionFactory().getMetadata().getName())
                ? this.databaseClient.sql("select pg_advisory_xact_lock(:lock_class, hashtext(:lock_key))")
                .bind("lock_class", TENANT_QUOTA_LOCK_CLASS)
                .bind("lock_key", tenant.getId() + "/" + quota.getKey())
                .fetch().rowsUpdated().then()
                : Mono.empty();
        return lock
                .then(deleteTenantQuota(tenant, quota.getKey()))
                .then(Mono.defer(() -> createQuota(tenant, quota)));
    }

    @Override
    public Mono<Long> deleteTenantQuota(Tenant tenant, String key) {
        return this.databaseClient
                .sql("delete from s_system.quota where tenant_id = :tenant_id and key = :key and scope = 'tenant'")
                .bind("tenant_id", tenant.getId())
                .bind("key", key)
                .fetch().rowsUpdated();
    }
}
