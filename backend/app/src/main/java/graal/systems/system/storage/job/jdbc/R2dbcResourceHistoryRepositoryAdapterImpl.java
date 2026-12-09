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
import graal.systems.system.ResourceHistory;
import graal.systems.system.adapter.ResourceHistoryRepositoryAdapter;
import graal.systems.core.Tenant;
import graal.systems.core.User;
import io.r2dbc.spi.Row;
import io.r2dbc.spi.RowMetadata;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.function.BiFunction;

@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class R2dbcResourceHistoryRepositoryAdapterImpl implements ResourceHistoryRepositoryAdapter {

    public final BiFunction<Row, RowMetadata, ResourceHistory> historyMapper = (row, meta) -> {
        ResourceHistory searchHistory = new ResourceHistory();
        searchHistory.setId(row.get("id", String.class));
        searchHistory.setResourceId(row.get("resource_id", String.class));
        searchHistory.setResourceType(row.get("resource_type", String.class));
        searchHistory.setCreated(row.get("created", Instant.class));
        return searchHistory;
    };

    private final DatabaseClient databaseClient;
    @Getter
    private final ObjectMapper objectMapper;

    @Override
    public Flux<ResourceHistory> findHistoryForUser(Tenant tenant, User user) {
        return this.databaseClient
                .sql("select * from s_system.resource_history where tenant_id = :tenant_id and user_id = :user order by created desc limit 50")
                .bind("tenant_id", tenant.getId())
                .bind("user", user.getId())
                .map(this.historyMapper)
                .all();
    }

    @Override
    public Mono<Void> addHistoryForUser(Tenant tenant, ResourceHistory history, User user) {
        return this.databaseClient
                .sql("""
                        insert into s_system.resource_history(
                            id,
                            tenant_id,
                            user_id,
                            resource_id, 
                            resource_type, 
                            created
                        ) values (
                            :id,
                            :tenant_id,
                            :user, 
                            :resource_id, 
                            :resource_type, 
                            :created
                        )
                        on conflict on constraint resource_history_3_constraint_1
                        do nothing
                        """)
                .bind("id", history.getId())
                .bind("tenant_id", tenant.getId())
                .bind("user", user.getId())
                .bind("resource_id", history.getResourceId())
                .bind("resource_type", history.getResourceType())
                .bind("created", history.getCreated())
                .then()
                .then(this.databaseClient
                        .sql("""
                                delete from s_system.resource_history
                                where tenant_id = :tenant_id and user_id = :user and id not in (
                                    select id from s_system.resource_history
                                    where tenant_id = :tenant_id and user_id = :user
                                    order by created desc
                                    limit 10
                                )
                                """)
                        .bind("tenant_id", tenant.getId())
                        .bind("user", user.getId())
                        .then()
                );
    }
}
