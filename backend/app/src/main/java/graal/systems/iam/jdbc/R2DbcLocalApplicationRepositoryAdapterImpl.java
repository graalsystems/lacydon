package graal.systems.iam.jdbc;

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

import graal.systems.core.NothingWrittenException;
import graal.systems.iam.StandardErrorCodes;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import graal.systems.core.Application;
import graal.systems.core.Tenant;
import graal.systems.core.json.JsonUtils;
import graal.systems.iam.adapter.LocalApplicationRepositoryAdapter;
import io.r2dbc.spi.Row;
import io.r2dbc.spi.RowMetadata;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;
import java.util.function.BiFunction;

import static org.springframework.r2dbc.core.Parameter.fromOrEmpty;

@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class R2DbcLocalApplicationRepositoryAdapterImpl implements LocalApplicationRepositoryAdapter {

    public final BiFunction<Row, RowMetadata, Application> applicationMapper = (row, meta) -> {
        Application application = new Application();
        application.setId(row.get("id", String.class));
        application.setTenantId(row.get("tenant_id", String.class));
        application.setUserId(row.get("user_id", String.class));
        application.setRemoteApplicationId(row.get("remote_application_id", String.class));
        application.setName(row.get("name", String.class));
        application.setDescription(row.get("description", String.class));
        application.setUpdated(row.get("updated", Instant.class));
        application.setCreated(row.get("created", Instant.class));
        application.setMetadata(JsonUtils.parseJson(getObjectMapper(), row.get("metadata", String.class), new TypeReference<>() {
        }));
        return application;
    };

    private final DatabaseClient databaseClient;
    @Getter
    private final ObjectMapper objectMapper;

    @Override
    public Mono<Application> createApplication(Tenant tenant, Application application) {
        return this.databaseClient
                .sql("""
                        insert into s_iam.application(
                            id,
                            tenant_id,
                            remote_application_id,
                            name,
                            description,
                            user_id,
                            created, 
                            updated,
                            metadata
                        ) values (
                            :id,
                            :tenant_id,
                            :remote_application_id, 
                            :name,
                            :description,
                            :user_id,
                            :created, 
                            :updated,
                            :metadata
                        )
                        """)
                .bind("id", application.getId())
                .bind("tenant_id", tenant.getId())
                .bind("remote_application_id", application.getRemoteApplicationId())
                .bind("name", application.getName())
                .bind("description", fromOrEmpty(application.getDescription(), String.class))
                .bind("user_id", application.getUserId())
                .bind("created", application.getCreated())
                .bind("updated", application.getUpdated())
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, application.getMetadata(), new TypeReference<>() {
                }), String.class))
                .then()
                .thenReturn(application);
    }


    @Override
    public Mono<Void> deleteApplicationById(Tenant tenant, String id) {
        return this.databaseClient
                .sql("delete from s_iam.application where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("id", id)
                .fetch().rowsUpdated()
                // Debt 29: zero rows deleted = nothing happened → 404, not 202.
                .flatMap(NothingWrittenException.atLeastOne(() -> StandardErrorCodes.APPLICATION_NOT_FOUND.getError(id)));
    }


    @Transactional(readOnly = true)
    @Override
    public Flux<Application> findApplicationsByUser(Tenant tenant, String userId) {
        String sql = "select * from s_iam.application where tenant_id = :tenant_id and user_id= :user_id";
        return this.databaseClient
                .sql(sql)
                .bind("tenant_id", tenant.getId())
                .bind("user_id", userId)
                .map(this.applicationMapper)
                .all();
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<Application> findApplications(Tenant tenant) {
        String sql = "select * from s_iam.application where tenant_id = :tenant_id ";
        return this.databaseClient
                .sql(sql)
                .bind("tenant_id", tenant.getId())
                .map(this.applicationMapper)
                .all();
    }

    @Transactional(readOnly = true)
    public Mono<Application> findApplicationById(Tenant tenant, String id, String userId) {
        return this.databaseClient
                .sql("select * from s_iam.application where tenant_id = :tenant_id and id = :id and user_id= :user_id")
                .bind("tenant_id", tenant.getId())
                .bind("user_id", userId)
                .bind("id", id)
                .map(this.applicationMapper)
                .one();
    }

    @Transactional(readOnly = true)
    public Mono<Application> findApplicationById(Tenant tenant, String id) {
        return this.databaseClient
                .sql("select * from s_iam.application where tenant_id = :tenant_id and id = :id ")
                .bind("tenant_id", tenant.getId())
                .bind("id", id)
                .map(this.applicationMapper)
                .one();
    }

    @Transactional(readOnly = true)
    public Mono<Application> findApplicationByName(Tenant tenant, String name, String userId) {
        return this.databaseClient
                .sql("select * from s_iam.application where tenant_id = :tenant_id and name = :name and user_id= :user_id")
                .bind("tenant_id", tenant.getId())
                .bind("name", name)
                .bind("user_id", userId)
                .map(this.applicationMapper)
                .one();
    }

    @Transactional(readOnly = true)
    public Mono<Application> findApplicationByRemoteApplicationId(Tenant tenant, String remoteApplicationId) {
        return this.databaseClient
                .sql("select * from s_iam.application where tenant_id = :tenant_id and remote_application_id = :remote_application_id")
                .bind("tenant_id", tenant.getId())
                .bind("remote_application_id", remoteApplicationId)
                .map(this.applicationMapper)
                .one();
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<Application> findApplicationsByIds(Tenant tenant, List<String> ids) {
        if (ids == null || ids.isEmpty()) {
            return Flux.empty();
        }
        return this.databaseClient
                .sql("select * from s_iam.application where tenant_id = :tenant_id and id = any(:ids)")
                .bind("tenant_id", tenant.getId())
                .bind("ids", ids.toArray(String[]::new))
                .map(this.applicationMapper)
                .all();
    }
}
