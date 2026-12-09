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
import graal.systems.system.SearchHistory;
import graal.systems.system.adapter.SearchHistoryRepositoryAdapter;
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
public class R2dbcSearchHistoryRepositoryAdapterImpl implements SearchHistoryRepositoryAdapter {

    public final BiFunction<Row, RowMetadata, SearchHistory> historyMapper = (row, meta) -> {
        SearchHistory searchHistory = new SearchHistory();
        searchHistory.setId(row.get("id", String.class));
        searchHistory.setTerm(row.get("term", String.class));
        searchHistory.setCreated(row.get("created", Instant.class));
        return searchHistory;
    };

    private final DatabaseClient databaseClient;
    @Getter
    private final ObjectMapper objectMapper;

    @Override
    public Flux<SearchHistory> findHistoryForUser(Tenant tenant, User user) {
        return this.databaseClient
                .sql("select * from s_system.search_history where tenant_id = :tenant_id and user_id = :user order by created desc")
                .bind("tenant_id", tenant.getId())
                .bind("user", user.getId())
                .map(this.historyMapper)
                .all();
    }

    @Override
    public Mono<Void> addHistoryForUser(Tenant tenant, SearchHistory history, User user) {
        return this.databaseClient
                .sql("""
                        insert into s_system.search_history(
                            id,
                            tenant_id,
                            user_id,
                            term,
                            created
                        ) values (
                            :id,
                            :tenant_id,
                            :user, 
                            :term, 
                            :created
                        )
                        on conflict on constraint search_history_3_constraint_1
                        do nothing
                        """)
                .bind("id", history.getId())
                .bind("tenant_id", tenant.getId())
                .bind("term", history.getTerm())
                .bind("user", user.getId())
                .bind("created", history.getCreated())
                .then()
                .then(this.databaseClient
                        .sql("""
                                delete from s_system.search_history
                                where tenant_id = :tenant_id and user_id = :user and id not in (
                                    select id from s_system.search_history
                                    where tenant_id = :tenant_id and user_id = :user
                                    order by created desc
                                    limit 5
                                )
                                """)
                        .bind("tenant_id", tenant.getId())
                        .bind("user", user.getId())
                        .then()
                );
    }
}
