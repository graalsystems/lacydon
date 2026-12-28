package graal.systems.system.storage.job.jdbc;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.security.rbac.ReadableRows;
import io.r2dbc.spi.Row;
import io.r2dbc.spi.RowMetadata;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.r2dbc.core.DatabaseClient;
import reactor.core.publisher.Mono;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;

/** One page of a list of what the caller may read, and the total of the same rows. */
final class ReadablePages {

    private ReadablePages() {
    }

    /**
     * @param from       {@code from <table> where <conditions>}, written once for the rows and their count
     * @param values     the values bound in {@code from}
     * @param inProjects whether the table has a {@code project_id}
     * @param order      a total order, otherwise two pages may show the same row and miss another
     */
    static <T> Mono<Page<T>> read(DatabaseClient client, String from, Map<String, Object> values, ReadableRows readable,
                                  boolean inProjects, String order, Pageable pageable,
                                  BiFunction<Row, RowMetadata, T> mapper) {
        if (readable.isEmpty()) {
            return Mono.just(new PageImpl<>(List.of(), pageable, 0));
        }
        Map<String, Object> bound = new HashMap<>(values);
        String condition = from;
        if (!readable.all()) {
            bound.put("readable", readable.ids().toArray(new String[0]));
            if (inProjects) {
                bound.put("readable_projects", readable.projectIds().toArray(new String[0]));
                condition += " and (id = any(:readable) or project_id = any(:readable_projects))";
            } else {
                condition += " and id = any(:readable)";
            }
        }
        Mono<List<T>> rows = client.sql("select * " + condition + " order by " + order + " limit :limit offset :offset")
                .bindValues(bound)
                .bind("limit", pageable.getPageSize())
                .bind("offset", pageable.getOffset())
                .map(mapper)
                .all()
                .collectList();
        Mono<Long> total = client.sql("select count(*) as total " + condition)
                .bindValues(bound)
                .map((row, meta) -> row.get("total", Long.class))
                .one();
        return Mono.zip(rows, total).map(t -> new PageImpl<>(t.getT1(), pageable, t.getT2()));
    }
}
