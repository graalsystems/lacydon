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

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import graal.systems.system.Infrastructure;
import graal.systems.system.InfrastructureTenantConfiguration;
import graal.systems.system.adapter.InfrastructureTenantConfigurationRepositoryAdapter;
import graal.systems.core.Tenant;
import graal.systems.core.adapter.TenantSecretStore;
import graal.systems.core.json.JsonUtils;
import io.r2dbc.spi.Row;
import io.r2dbc.spi.RowMetadata;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.UUID;
import java.util.function.BiFunction;

import static org.springframework.r2dbc.core.Parameter.fromOrEmpty;

@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class R2dbcInfrastructureTenantConfigurationRepositoryAdapterImpl implements InfrastructureTenantConfigurationRepositoryAdapter {

    public final BiFunction<Row, RowMetadata, InfrastructureTenantConfiguration> mapper = (row, meta) -> {
        InfrastructureTenantConfiguration configuration = new InfrastructureTenantConfiguration();
        configuration.setId(row.get("id", String.class));
        configuration.setTenantId(row.get("tenant_id", String.class));
        configuration.setInfrastructureId(row.get("infrastructure_id", String.class));
        configuration.setUpdated(row.get("updated", Instant.class));
        configuration.setCreated(row.get("created", Instant.class));
        // 2026-10-31 : comme s_system.infrastructure.metadata (#484), les clés nommées comme un secret sont scellées en
        // base (InfrastructureMetadataSecrets.tenantConfigurationKey) et ouvertes ici, marquées secrètes.
        configuration.setMetadata(InfrastructureMetadataSecrets.open(tenantSecretStore(), row.get("tenant_id", String.class),
                row.get("id", String.class), JsonUtils.parseJson(getObjectMapper(), row.get("metadata", String.class), new TypeReference<>() {
                }), InfrastructureMetadataSecrets::tenantConfigurationKey));
        configuration.setPeeringOptions(JsonUtils.parseJson(getObjectMapper(), row.get("peering_options", String.class), new TypeReference<>() {
        }));
        return configuration;
    };

    private final DatabaseClient databaseClient;

    @Getter
    private final ObjectMapper objectMapper;

    private final ObjectProvider<TenantSecretStore> tenantSecretStoreProvider;

    private TenantSecretStore tenantSecretStore() {
        return this.tenantSecretStoreProvider.getIfAvailable();
    }

    @Transactional(readOnly = true)
    @Override
    public Mono<InfrastructureTenantConfiguration> findConfigurationById(Tenant tenant, String id) {
        return this.databaseClient
                .sql("select * from s_system.infrastructure_tenant_configuration where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("id", id)
                .map(this.mapper)
                .one();
    }

    @Override
    public Mono<InfrastructureTenantConfiguration> createConfiguration(Tenant tenant, Infrastructure infrastructure, InfrastructureTenantConfiguration configuration) {
        configuration.setId(UUID.randomUUID().toString());
        configuration.setInfrastructureId(infrastructure.getId());
        configuration.setTenantId(tenant.getId());
        return this.databaseClient
                .sql("""
                        insert into s_system.infrastructure_tenant_configuration (
                            id, 
                            tenant_id,
                            infrastructure_id,
                            peering_options,
                            metadata,
                            created,
                            updated
                        ) values (
                            :id,
                            :tenant_id,
                            :infrastructure_id, 
                            :peering_options, 
                            :metadata, 
                            :created,
                            :updated
                        )
                        """)
                .bind("id", configuration.getId())
                .bind("tenant_id", configuration.getTenantId())
                .bind("infrastructure_id", configuration.getInfrastructureId())
                .bind("peering_options", fromOrEmpty(JsonUtils.toJson(this.objectMapper, configuration.getPeeringOptions(), new TypeReference<>() {
                }), String.class))
                .bind("created", configuration.getCreated())
                .bind("updated", configuration.getUpdated())
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, InfrastructureMetadataSecrets.forStorage(tenantSecretStore(),
                        configuration.getTenantId(), configuration.getId(), configuration.getMetadata(),
                        InfrastructureMetadataSecrets::tenantConfigurationKey), new TypeReference<>() {
                }), String.class))
                .then()
                .thenReturn(configuration);
    }

    @Override
    public Mono<Void> deleteConfigurationByInfrastructure(Tenant tenant, Infrastructure infrastructure) {
        return this.databaseClient
                .sql("delete from s_system.infrastructure_tenant_configuration where tenant_id = :tenant_id and infrastructure_id = :infrastructure_id")
                .bind("tenant_id", tenant.getId())
                .bind("infrastructure_id", infrastructure.getId())
                .then();
    }

    @Override
    public Mono<Void> deleteConfigurationById(Tenant tenant, String id) {
        return this.databaseClient
                .sql("delete from s_system.infrastructure_tenant_configuration where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("id", id)
                .then();
    }

    @Override
    public Flux<InfrastructureTenantConfiguration> findConfigurations(Tenant tenant) {
        return this.databaseClient
                .sql("select * from s_system.infrastructure_tenant_configuration where tenant_id = :tenant_id")
                .bind("tenant_id", tenant.getId())
                .map(this.mapper)
                .all();
    }

    @Override
    public Mono<InfrastructureTenantConfiguration> findConfigurationByInfrastructure(Tenant tenant, Infrastructure infrastructure) {
        return this.databaseClient
                .sql("select * from s_system.infrastructure_tenant_configuration where tenant_id = :tenant_id and infrastructure_id = :infrastructure_id")
                .bind("tenant_id", tenant.getId())
                .bind("infrastructure_id", infrastructure.getId())
                .map(this.mapper)
                .one();
    }

    @Override
    public Mono<Void> updateConfiguration(Tenant tenant, InfrastructureTenantConfiguration configuration) {
        return this.databaseClient
                .sql("""
                        update s_system.infrastructure_tenant_configuration set 
                        updated = :updated
                        where tenant_id = :tenant_id and id = :id
                        """)
                .bind("id", fromOrEmpty(configuration.getId(), String.class))
                .bind("updated", configuration.getUpdated())
                .bind("tenant_id", fromOrEmpty(tenant.getId(), String.class))
                .then();
    }
}
