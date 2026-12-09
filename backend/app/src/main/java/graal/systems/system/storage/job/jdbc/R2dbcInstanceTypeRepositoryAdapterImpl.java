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

import tools.jackson.databind.ObjectMapper;
import graal.systems.system.InstanceType;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.adapter.InstanceTypeRepositoryAdapter;
import graal.systems.core.Tenant;
import io.r2dbc.spi.Row;
import io.r2dbc.spi.RowMetadata;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.unit.DataSize;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.function.BiFunction;

@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class R2dbcInstanceTypeRepositoryAdapterImpl implements InstanceTypeRepositoryAdapter {

    public final BiFunction<Row, RowMetadata, InstanceType> instanceTypeMapper = (row, meta) -> {
        InstanceType instanceType = new InstanceType();
        instanceType.setId(row.get("id", String.class));
        instanceType.setCpus(row.get("cpus", Double.class));
        instanceType.setFamily(row.get("family", String.class));
        instanceType.setGeneration(row.get("generation", Integer.class));

        String gpusMemory = row.get("gpu_memory", String.class);
        instanceType.setGpuMemory(StringUtils.isBlank(gpusMemory) ? null : DataSize.parse(gpusMemory));

        // Colonne facultative : NULL n'est pas « une carte » (l'unboxing sortait en NullPointerException).
        Integer gpus = row.get("gpus", Integer.class);
        instanceType.setGpus(gpus == null ? 0 : gpus);

        String memory = row.get("memory", String.class);
        instanceType.setMemory(StringUtils.isBlank(memory) ? null : DataSize.parse(memory));

        String storage = row.get("storage", String.class);
        instanceType.setStorage(StringUtils.isBlank(storage) ? null : DataSize.parse(storage));
        return instanceType;
    };

    private final DatabaseClient databaseClient;
    @Getter
    private final ObjectMapper objectMapper;

    @Transactional(readOnly = true)
    public Mono<InstanceType> findInstanceTypeById(Tenant tenant, String id) {
        return this.databaseClient
                .sql("select * from s_system.instance_type where id = :id")
                .bind("id", id)
                .map(this.instanceTypeMapper)
                .one();
    }

    @Transactional(readOnly = true)
    public Flux<InstanceType> findInstanceTypes(Tenant tenant) {
        return this.databaseClient
                .sql("select * from s_system.instance_type")
                .map(this.instanceTypeMapper)
                .all();
    }

    @Override
    public Mono<InstanceType> createInstanceType(InstanceType instanceType) {
        return this.databaseClient
                .sql("""
                        insert into s_system.instance_type (id, cpus, family, generation, gpus, gpu_memory, memory, storage)
                        values (:id, :cpus, :family, :generation, :gpus, :gpu_memory, :memory, :storage)
                        """)
                .bind("id", instanceType.getId())
                .bind("cpus", java.math.BigDecimal.valueOf(instanceType.getCpus()))
                .bind("family", instanceType.getFamily())
                .bind("generation", instanceType.getGeneration())
                .bind("gpus", instanceType.getGpus())
                .bind("gpu_memory", org.springframework.r2dbc.core.Parameter.fromOrEmpty(
                        instanceType.getGpuMemory() == null ? null : instanceType.getGpuMemory().toMegabytes() + "MB", String.class))
                .bind("memory", instanceType.getMemory().toMegabytes() + "MB")
                .bind("storage", instanceType.getStorage().toMegabytes() + "MB")
                .then()
                .thenReturn(instanceType);
    }

    /**
     * Un job nomme ses types dans ses options (JSON : {@code "instance_type"}, {@code
     * "worker_instance_type"}…), un run dans {@code instance_type}, un espace dans le sien. Le test
     * sur le JSON des options est textuel et volontairement LARGE : mieux vaut refuser une suppression
     * à tort que retirer un type qu'un job planifié lancera cette nuit.
     */
    @Override
    public Mono<Boolean> isInstanceTypeUsed(String id) {
        return this.databaseClient
                .sql("""
                        select (exists (select 1 from s_system.job where options like :quoted)
                             or exists (select 1 from s_system.run where instance_type = :id)
                             or exists (select 1 from s_system.workspace where instance_type = :id)) as used
                        """)
                .bind("quoted", "%\"" + id.replace("%", "\\%").replace("_", "\\_") + "\"%")
                .bind("id", id)
                .map(row -> Boolean.TRUE.equals(row.get("used", Boolean.class)))
                .one()
                .defaultIfEmpty(false);
    }

    @Override
    public Mono<Void> deleteInstanceTypeById(String id) {
        return this.databaseClient
                .sql("delete from s_system.instance_type where id = :id")
                .bind("id", id)
                .fetch().rowsUpdated()
                .flatMap(graal.systems.core.NothingWrittenException.atLeastOne(() -> StandardErrorCodes.INSTANCE_TYPE_NOT_FOUND.getError(id)));
    }
}
