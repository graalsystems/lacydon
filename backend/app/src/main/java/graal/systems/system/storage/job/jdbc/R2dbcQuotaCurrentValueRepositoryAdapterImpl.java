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
import graal.systems.system.adapter.QuotaCurrentValueRepositoryAdapter;
import graal.systems.core.Tenant;
import io.r2dbc.spi.Row;
import io.r2dbc.spi.RowMetadata;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.CollectionUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.function.Tuple2;
import reactor.util.function.Tuples;

import java.util.List;
import java.util.UUID;
import java.util.function.BiFunction;

@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class R2dbcQuotaCurrentValueRepositoryAdapterImpl implements QuotaCurrentValueRepositoryAdapter {

    public final BiFunction<Row, RowMetadata, Tuple2<String, Integer>> tuple2Mapper = (row, meta) -> Tuples.of(row.get("key", String.class), row.get("current", Integer.class));

    private final DatabaseClient databaseClient;

    @Transactional(readOnly = false)
    @Override
    public Mono<Tuple2<String, Integer>> incrementOrDecrementValueForQuota(Tenant tenant, Quota quota, Integer plusOrMinus) {
        return this.databaseClient
                .sql("""
                        INSERT INTO s_system.quota_current (id,tenant_id, key, current)
                        VALUES(:id,:tenant_id,:key,:current)
                        ON CONFLICT ON CONSTRAINT quota_current_3_constraint_1
                        DO
                        UPDATE SET current = quota_current.current + :current
                        RETURNING *;
                        """)
                .bind("id", UUID.randomUUID().toString())
                .bind("tenant_id", tenant.getId())
                .bind("key", quota.getKey())
                .bind("current", plusOrMinus)
                .map(this.tuple2Mapper)
                .one()
                ;
    }

    @Transactional(readOnly = true)
    @Override
    public Mono<Tuple2<String, Integer>> findCurrentValueForQuota(Tenant tenant, Quota quota) {
        return this.databaseClient
                .sql("select * from s_system.quota_current where tenant_id = :tenant_id and key = :key")
                .bind("tenant_id", tenant.getId())
                .bind("key", quota.getKey())
                .map(this.tuple2Mapper)
                .one();
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<Tuple2<String, Integer>> findCurrentValueForQuotas(Tenant tenant, List<Quota> quotas) {
        if (CollectionUtils.isEmpty(quotas)) {
            return Flux.empty();
        }
        return this.databaseClient
                .sql("select * from s_system.quota_current where tenant_id = :tenant_id and key in (:keys)")
                .bind("tenant_id", tenant.getId())
                .bind("keys", quotas.stream().map(Quota::getKey).toList())
                .map(this.tuple2Mapper)
                .all();
    }
}
