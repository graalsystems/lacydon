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
import graal.systems.core.Group;
import graal.systems.core.Tenant;
import graal.systems.core.json.JsonUtils;
import graal.systems.iam.adapter.LocalGroupRepositoryAdapter;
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
import java.util.UUID;
import java.util.function.BiFunction;

import static org.springframework.r2dbc.core.Parameter.fromOrEmpty;

@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class R2DbcLocalGroupRepositoryAdapterImpl implements LocalGroupRepositoryAdapter {

    public final BiFunction<Row, RowMetadata, Group> groupMapper = (row, meta) -> {
        Group group = new Group();
        group.setId(row.get("id", String.class));
        group.setTenantId(row.get("tenant_id", String.class));
        group.setName(row.get("name", String.class));
        group.setDescription(row.get("description", String.class));
        group.setUpdated(row.get("updated", Instant.class));
        group.setCreated(row.get("created", Instant.class));
        group.setMetadata(JsonUtils.parseJson(getObjectMapper(), row.get("metadata", String.class), new TypeReference<>() {
        }));
        group.setLocked(row.get("locked", Boolean.class));
        return group;
    };

    private final DatabaseClient databaseClient;
    @Getter
    private final ObjectMapper objectMapper;

    @Override
    public Mono<Group> createGroup(Tenant tenant, Group group) {
        return this.databaseClient
                .sql("""
                        insert into s_iam.group(
                            id,
                            tenant_id,
                            name,
                            description,
                            created, 
                            updated,
                            metadata,
                            locked
                        ) values (
                            :id,
                            :tenant_id,
                            :name, 
                            :description,
                            :created, 
                            :updated,
                            :metadata,
                            :locked
                        )
                        """)
                .bind("id", group.getId())
                .bind("tenant_id", tenant.getId())
                .bind("name", group.getName())
                .bind("description", fromOrEmpty(group.getDescription(), String.class))
                .bind("created", group.getCreated())
                .bind("updated", group.getUpdated())
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, group.getMetadata(), new TypeReference<>() {
                }), String.class))
                .bind("locked", group.isLocked())
                .then()
                .thenReturn(group);
    }

    @Override
    public Mono<Group> updateGroup(Tenant tenant, Group group) {
        return this.databaseClient
                .sql("""
                        update s_iam.group set 
                        name = :name,
                        description = :description,
                        updated = :updated,
                        metadata = :metadata,
                        locked = :locked
                        where tenant_id = :tenant_id and id = :id
                        """)
                .bind("id", group.getId())
                .bind("tenant_id", tenant.getId())
                .bind("name", group.getName())
                // Optional, as at creation: `bind(name, null)` threw "must not be null" (2026-10-06).
                .bind("description", fromOrEmpty(group.getDescription(), String.class))
                .bind("updated", group.getUpdated())
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, group.getMetadata(), new TypeReference<>() {
                }), String.class))
                .bind("locked", group.isLocked())
                .fetch().rowsUpdated()
                // Debt 29: zero rows written = the resource is no longer there (or out of scope) → 404, not 200.
                .flatMap(NothingWrittenException.atLeastOne(group, () -> StandardErrorCodes.GROUP_NOT_FOUND.getError(group.getId())));
    }

    /**
     * The group, its memberships AND the assignments of which it is the principal (2026-10-03): without
     * them, `role_assignment` kept rows pointing to a vanished principal, listed by
     * `GET /assignments` and counted by the sharing screens.
     */
    @Override
    public Mono<Void> deleteGroupById(Tenant tenant, String id) {
        return this.databaseClient
                .sql("delete from s_iam.role_assignment where tenant_id = :tenant_id and principal_type = 'group' and principal_id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("id", id)
                .then()
                .then(this.databaseClient
                        .sql("delete from s_iam.group_member where tenant_id = :tenant_id and group_id = :id")
                        .bind("tenant_id", tenant.getId())
                        .bind("id", id)
                        .then())
                .then(this.databaseClient
                        .sql("delete from s_iam.group where tenant_id = :tenant_id and id = :id")
                        .bind("tenant_id", tenant.getId())
                        .bind("id", id)
                        .fetch().rowsUpdated()
                        // Debt 29: zero rows deleted = nothing happened → 404, not 202.
                        .flatMap(NothingWrittenException.atLeastOne(() -> StandardErrorCodes.GROUP_NOT_FOUND.getError(id))));
    }

    @Override
    public Mono<Void> deleteGroups(Tenant tenant) {
        return this.databaseClient
                .sql("delete from s_iam.group_member where tenant_id = :tenant_id")
                .bind("tenant_id", tenant.getId())
                .then()
                .then(this.databaseClient
                        .sql("delete from s_iam.group where tenant_id = :tenant_id ")
                        .bind("tenant_id", tenant.getId())
                        .then());
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<String> findMemberIds(Tenant tenant, String groupId) {
        return this.databaseClient
                .sql("select user_id from s_iam.group_member where tenant_id = :tenant_id and group_id = :group_id order by created, user_id")
                .bind("tenant_id", tenant.getId())
                .bind("group_id", groupId)
                .map(row -> row.get("user_id", String.class))
                .all();
    }

    @Override
    public Mono<Void> addMember(Tenant tenant, String groupId, String userId) {
        return this.databaseClient
                .sql("""
                        insert into s_iam.group_member(tenant_id, group_id, user_id, created)
                        values (:tenant_id, :group_id, :user_id, :created)
                        on conflict (tenant_id, group_id, user_id) do nothing
                        """)
                .bind("tenant_id", tenant.getId())
                .bind("group_id", groupId)
                .bind("user_id", userId)
                .bind("created", java.time.Instant.now())
                .then();
    }

    @Override
    public Mono<Boolean> removeMember(Tenant tenant, String groupId, String userId) {
        return this.databaseClient
                .sql("delete from s_iam.group_member where tenant_id = :tenant_id and group_id = :group_id and user_id = :user_id")
                .bind("tenant_id", tenant.getId())
                .bind("group_id", groupId)
                .bind("user_id", userId)
                .fetch().rowsUpdated()
                .map(rows -> rows > 0);
    }


    @Transactional(readOnly = true)
    @Override
    public Flux<Group> findGroups(Tenant tenant) {
        String sql = "select * from s_iam.group where tenant_id = :tenant_id";
        return this.databaseClient
                .sql(sql)
                .bind("tenant_id", tenant.getId())
                .map(this.groupMapper)
                .all();
    }

    @Transactional(readOnly = true)
    public Mono<Group> findGroupById(Tenant tenant, String id) {
        return this.databaseClient
                .sql("select * from s_iam.group where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("id", id)
                .map(this.groupMapper)
                .one();
    }

    @Transactional(readOnly = true)
    public Mono<Group> findGroupByName(Tenant tenant, String name) {
        return this.databaseClient
                .sql("select * from s_iam.group where tenant_id = :tenant_id and name = :name")
                .bind("tenant_id", tenant.getId())
                .bind("name", name)
                .map(this.groupMapper)
                .one();
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<Group> findGroupsByIds(Tenant tenant, List<String> ids) {
        if (ids == null || ids.isEmpty()) {
            return Flux.empty();
        }
        return this.databaseClient
                .sql("select * from s_iam.group where tenant_id = :tenant_id and id = any(:ids)")
                .bind("tenant_id", tenant.getId())
                .bind("ids", ids.toArray(String[]::new))
                .map(this.groupMapper)
                .all();
    }
}
