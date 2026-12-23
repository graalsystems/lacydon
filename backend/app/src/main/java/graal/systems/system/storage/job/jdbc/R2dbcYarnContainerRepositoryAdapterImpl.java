package graal.systems.system.storage.job.jdbc;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.system.YarnContainer;
import graal.systems.system.adapter.YarnContainerRepositoryAdapter;
import io.r2dbc.spi.Row;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.r2dbc.core.Parameter;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.List;

/**
 * {@code s_system.yarn_container} (ADR 0105, lot H7). {@code timestamptz} column, bound through a UTC
 * {@code OffsetDateTime} (like {@code single_use}). One insert per container, {@code on conflict do nothing}:
 * an already
 * recorded slot (re-request by the ApplicationMaster) is neither recounted nor rebilled.
 */
@Service
public class R2dbcYarnContainerRepositoryAdapterImpl implements YarnContainerRepositoryAdapter {

    private final DatabaseClient databaseClient;

    @Autowired
    public R2dbcYarnContainerRepositoryAdapterImpl(DatabaseClient databaseClient) {
        this.databaseClient = databaseClient;
    }

    @Override
    public Flux<YarnContainer> findByRuns(Tenant tenant, Collection<String> runIds) {
        if (runIds == null || runIds.isEmpty()) {
            return Flux.empty();
        }
        return this.databaseClient.sql("""
                        select run_id, slot, tenant_id, job_id, application_id, vcores, memory_mb, pod_memory_mb,
                               instance_type, created
                        from s_system.yarn_container
                        where tenant_id = :tenant_id and run_id = any(:run_ids)
                        order by run_id, slot
                        """)
                .bind("tenant_id", tenant.getId())
                .bind("run_ids", runIds.toArray(String[]::new))
                .map((row, meta) -> map(row))
                .all();
    }

    @Override
    public Mono<Long> insert(Tenant tenant, List<YarnContainer> containers) {
        return Flux.fromIterable(containers)
                .concatMap(c -> this.databaseClient.sql("""
                                insert into s_system.yarn_container (run_id, slot, tenant_id, job_id, application_id, vcores,
                                                                     memory_mb, pod_memory_mb, instance_type, created)
                                values (:run_id, :slot, :tenant_id, :job_id, :application_id, :vcores, :memory_mb,
                                        :pod_memory_mb, :instance_type, :created)
                                on conflict (run_id, slot) do nothing
                                """)
                        .bind("run_id", c.runId())
                        .bind("slot", c.slot())
                        .bind("tenant_id", tenant.getId())
                        .bind("job_id", c.jobId())
                        .bind("application_id", c.applicationId())
                        .bind("vcores", c.vcores())
                        .bind("memory_mb", c.memoryMb())
                        .bind("pod_memory_mb", c.podMemoryMb())
                        .bind("instance_type", Parameter.fromOrEmpty(c.instanceType(), String.class))
                        .bind("created", OffsetDateTime.ofInstant(c.created(), ZoneOffset.UTC))
                        .fetch()
                        .rowsUpdated())
                .reduce(0L, Long::sum);
    }

    private static YarnContainer map(Row row) {
        OffsetDateTime created = row.get("created", OffsetDateTime.class);
        Number vcores = row.get("vcores", Number.class);
        Number memory = row.get("memory_mb", Number.class);
        Number pod = row.get("pod_memory_mb", Number.class);
        return new YarnContainer(row.get("tenant_id", String.class), row.get("run_id", String.class), row.get("job_id", String.class),
                row.get("application_id", String.class), row.get("slot", String.class), vcores == null ? 0 : vcores.intValue(),
                memory == null ? 0 : memory.longValue(), pod == null ? 0 : pod.longValue(), row.get("instance_type", String.class),
                created == null ? Instant.EPOCH : created.toInstant());
    }
}
