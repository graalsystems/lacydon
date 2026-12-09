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
import graal.systems.system.Event;
import graal.systems.core.Tenant;
import graal.systems.system.adapter.EventRepositoryAdapter;
import graal.systems.core.json.JsonUtils;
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
import java.util.UUID;
import java.util.function.BiFunction;

import static org.springframework.r2dbc.core.Parameter.fromOrEmpty;

@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class R2dbcEventRepositoryAdapterImpl implements EventRepositoryAdapter {

    public final BiFunction<Row, RowMetadata, Event> eventMapper = (row, meta) -> {
        Event event = new Event();
        event.setId(row.get("id", String.class));
        event.setTenantId(row.get("tenant_id", String.class));
        event.setMessage(row.get("message", String.class));
        event.setAt(row.get("at", Instant.class));
        event.setObjectId(row.get("object_id", String.class));
        event.setObjectType(row.get("object_type", String.class));
        event.setType(row.get("type", String.class));
        event.setMetadata(JsonUtils.parseJson(getObjectMapper(), row.get("metadata", String.class), new TypeReference<>() {
        }));
        return event;
    };

    private final DatabaseClient databaseClient;
    @Getter
    private final ObjectMapper objectMapper;

    @Override
    public Flux<Event> findEventsForObjectTypeAndId(Tenant tenant, String objectType, String objectId) {
        String sql = "select * from s_system.event " +
                "where tenant_id = :tenant_id and object_type = :object_type and object_id = :object_id order by at asc";
        return this.databaseClient
                .sql(sql)
                .bind("tenant_id", tenant.getId())
                .bind("object_type", objectType)
                .bind("object_id", objectId)
                .map(this.eventMapper)
                .all();
    }

    @Override
    public Mono<Event> createUniqueEventForObjectTypeAndId(Tenant tenant, Event event) {
        event.setId(UUID.randomUUID().toString());
        return this.databaseClient
                .sql("""
                        insert into s_system.event(
                            id, 
                            tenant_id, 
                            message,
                            at, 
                            object_id, 
                            object_type,
                            type,
                            metadata
                        ) values (
                            :id, 
                            :tenant_id, 
                            :message,
                            :at, 
                            :object_id, 
                            :object_type,
                            :type,
                            :metadata
                        )
                        on conflict on constraint event_3_constraint_1
                        do nothing
                        returning *
                        """)
                .bind("id", event.getId())
                .bind("tenant_id", tenant.getId())
                .bind("message", event.getMessage())
                .bind("at", event.getAt())
                .bind("object_id", event.getObjectId())
                .bind("object_type", event.getObjectType())
                .bind("type", event.getType())
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, event.getMetadata(), new TypeReference<>() {
                }), String.class))
                .map(this.eventMapper)
                .one();
    }
}
