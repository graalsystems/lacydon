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
import graal.systems.system.Change;
import graal.systems.system.DataWarehouse;
import graal.systems.system.adapter.ChangeRepositoryAdapter;
import graal.systems.core.Tenant;
import io.r2dbc.spi.*;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;
import java.util.function.BiFunction;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class R2dbcChangeRepositoryAdapterImpl implements ChangeRepositoryAdapter {

    private final DatabaseClient databaseClient;
    @Getter
    private final ObjectMapper objectMapper;

    public BiFunction<Row, RowMetadata, Change> changeMapper = (row, meta) -> {
        Change change = new Change();
        change.setId(row.get("id", String.class));
        change.setAuthor(row.get("author", String.class));
        change.setFilename(row.get("filename", String.class));
        change.setExecuted(row.get("executed", Instant.class));
        change.setType(row.get("type", String.class));
        change.setOrder(row.get("order", Integer.class));
        change.setHash(row.get("hash", String.class));
        change.setDescription(row.get("description", String.class));
        change.setComments(row.get("comments", String.class));
        change.setTag(row.get("tag", String.class));
        return change;
    };

    public BiFunction<Row, RowMetadata, Long> totalMapper = (row, meta) -> row.get("total", Long.class);

    @Override
    public Mono<Void> addChanges(Tenant tenant, DataWarehouse dataWarehouse, List<Change> changes) {
        return this.databaseClient.inConnectionMany(connection -> {
            Statement statement = connection.createStatement("""
                    insert into s_system.change (
                        id, 
                        tenant_id, 
                        datawarehouse_id, 
                        author,
                        filename,
                        executed,
                        type,
                        "order",
                        hash,
                        description, 
                        comments, 
                        tag
                    ) values (
                        $1, 
                        $2, 
                        $3, 
                        $4, 
                        $5, 
                        $6, 
                        $7, 
                        $8, 
                        $9, 
                        $10, 
                        $11, 
                        $12
                    ) 
                    on conflict (id)
                    do
                    update set
                    id = EXCLUDED.id, 
                    tenant_id = EXCLUDED.tenant_id, 
                    datawarehouse_id = EXCLUDED.datawarehouse_id, 
                    author = EXCLUDED.author,
                    filename = EXCLUDED.filename,
                    executed = EXCLUDED.executed,
                    type = EXCLUDED.type,
                    "order" = EXCLUDED.order,
                    hash = EXCLUDED.hash,
                    description = EXCLUDED.description, 
                    comments = EXCLUDED.comments, 
                    tag = EXCLUDED.tag
                    returning *;
                    """);
            for (int i = 0; i < changes.size(); i++) {
                Change change = changes.get(i);

                statement = statement
                        .bind("$1", change.getId())
                        .bind("$2", tenant.getId())
                        .bind("$3", dataWarehouse.getId())
                        .bind("$4", change.getAuthor())
                        .bind("$5", change.getFilename())
                        .bind("$6", change.getExecuted())
                        .bind("$7", change.getType())
                        .bind("$8", Parameters.in(R2dbcType.INTEGER, change.getOrder()))
                        .bind("$9", change.getHash())
                        .bind("$10", Parameters.in(R2dbcType.VARCHAR, change.getDescription()))
                        .bind("$11", Parameters.in(R2dbcType.VARCHAR, change.getComments()))
                        .bind("$12", Parameters.in(R2dbcType.VARCHAR, change.getTag()));

                if (i + 1 != changes.size()) {
                    statement = statement.add();
                }
            }
            if(changes.isEmpty()) {
                return Flux.empty();
            }
            return Flux.from(statement.execute())
                    .flatMap(result -> result.getRowsUpdated())
                    .doOnNext(data -> log.debug(": {}", data));
        }).then();
    }

    @Transactional(readOnly = true)
    @Override
    public Mono<Page<Change>> findChanges(Tenant tenant, DataWarehouse dataWarehouse, Pageable pageable) {
        String resultsSql = "select * from s_system.change where tenant_id = :tenant_id and datawarehouse_id = :datawarehouse_id "
                + "order by executed, \"order\", id limit :limit offset :offset";
        String countSql = "select count(*) as total from s_system.change where tenant_id = :tenant_id and datawarehouse_id = :datawarehouse_id";
        return Mono.zip(
                        this.databaseClient
                                .sql(resultsSql)
                                .bind("tenant_id", tenant.getId())
                                .bind("datawarehouse_id", dataWarehouse.getId())
                                .bind("limit", pageable.getPageSize())
                                .bind("offset", pageable.getOffset())
                                .map(this.changeMapper)
                                .all()
                                .collectList(),
                        this.databaseClient
                                .sql(countSql)
                                .bind("tenant_id", tenant.getId())
                                .bind("datawarehouse_id", dataWarehouse.getId())
                                .map(this.totalMapper)
                                .one()
                )
                .map(r -> new PageImpl<>(r.getT1(), pageable, r.getT2())); // TODO
    }
}
