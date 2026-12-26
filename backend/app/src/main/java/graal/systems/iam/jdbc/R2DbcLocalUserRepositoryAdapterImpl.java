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
import graal.systems.core.Tenant;
import graal.systems.core.User;
import graal.systems.core.json.JsonUtils;
import graal.systems.iam.adapter.LocalUserRepositoryAdapter;
import io.r2dbc.spi.Row;
import io.r2dbc.spi.RowMetadata;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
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

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class R2DbcLocalUserRepositoryAdapterImpl implements LocalUserRepositoryAdapter {

    public final BiFunction<Row, RowMetadata, User> userMapper = (row, meta) -> {
        User user = new User();
        user.setId(row.get("id", String.class));
        user.setRemoteUserId(row.get("remote_user_id", String.class));
        user.setFirstname(row.get("firstname", String.class));
        user.setLastname(row.get("lastname", String.class));
        user.setUsername(row.get("username", String.class));
        user.setEmail(row.get("email", String.class));
        user.setDescription(row.get("description", String.class));
        user.setPassword(row.get("password", String.class));
        user.setOrigin(row.get("origin", String.class));
        user.setUpdated(row.get("updated", Instant.class));
        user.setCreated(row.get("created", Instant.class));
        user.setMetadata(JsonUtils.parseJson(getObjectMapper(), row.get("metadata", String.class), new TypeReference<>() {
        }));
        user.setLocked(row.get("locked", Boolean.class));
        return user;
    };

    /**
     * What {@code s_iam.user.password} holds, for EVERY user. Until 2026-10-02 creation
     * wrote there the received password, IN CLEAR TEXT (the Keycloak adapter returns the user as it
     * received it); measured on dev: 2 rows out of 2. Nothing reads this column back to authenticate.
     * Purge of the earlier rows: changelog {@code iam-updates-1.0-mot-de-passe}.
     */
    public static final String STORED_PASSWORD = "***************";

    private final DatabaseClient databaseClient;
    @Getter
    private final ObjectMapper objectMapper;

    @Override
    public Mono<User> createUser(Tenant tenant, User user) {
        return this.databaseClient
                .sql("""
                        insert into s_iam.user(
                            id, 
                            tenant_id, 
                            remote_user_id, 
                            firstname,
                            lastname,
                            email,
                            description,
                            username,
                            origin,
                            password,
                            created, 
                            updated,
                            metadata,
                            locked
                        ) values (
                            :id, 
                            :tenant_id, 
                            :remote_user_id,
                            :firstname,
                            :lastname,
                            :email,
                            :description,
                            :username,
                            :origin,
                            :password,
                            :created, 
                            :updated,
                            :metadata,
                            :locked
                        )
                        on conflict on constraint unique_user_name
                        do
                        update set remote_user_id = :remote_user_id, updated = :updated
                        returning id
                        """)
                .bind("id", user.getId())
                .bind("tenant_id", tenant.getId())
                .bind("remote_user_id", fromOrEmpty(user.getRemoteUserId(), String.class))
                .bind("firstname", fromOrEmpty(user.getFirstname(), String.class))
                .bind("lastname", fromOrEmpty(user.getLastname(), String.class))
                .bind("email", user.getEmail())
                .bind("description", fromOrEmpty(user.getDescription(), String.class))
                .bind("username", user.getUsername())
                .bind("origin", fromOrEmpty(user.getOrigin(), String.class))
                // The password lives in Keycloak, and there only: the column only holds the mask.
                .bind("password", STORED_PASSWORD)
                .bind("created", user.getCreated())
                .bind("updated", user.getUpdated())
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, user.getMetadata(), new TypeReference<>() {
                }), String.class))
                .bind("locked", user.isLocked())
                // Debt 29 (2026-10-02): on conflict, the existing row keeps ITS id; returning the in-memory
                // object gave the UUID drawn by the caller, which designates no row.
                .map(row -> row.get("id", String.class))
                .one()
                .map(id -> {
                    user.setId(id);
                    return user;
                });
    }

    @Override
    public Mono<User> updateUser(Tenant tenant, User user) {
        log.debug("Update user {} on {}/{}", user.getUsername(), tenant.getName(), tenant.getId());
        return this.databaseClient
                .sql("""
                        update s_iam.user set 
                        remote_user_id = :remote_user_id, 
                        firstname = :firstname,
                        lastname = :lastname,
                        email = :email,
                        description = :description,
                        username = :username,
                        origin = coalesce(:origin, origin),
                        updated = :updated,
                        metadata = :metadata,
                        locked = :locked
                        where tenant_id = :tenant_id and id = :id
                        """)
                .bind("id", user.getId())
                .bind("tenant_id", tenant.getId())
                .bind("remote_user_id", fromOrEmpty(user.getRemoteUserId(), String.class))
                .bind("firstname", fromOrEmpty(user.getFirstname(), String.class))
                .bind("lastname", fromOrEmpty(user.getLastname(), String.class))
                .bind("email", user.getEmail())
                .bind("description", fromOrEmpty(user.getDescription(), String.class))
                .bind("username", user.getUsername())
                // ADR 0121: adopting an account through SCIM sets `origin = scim`; if absent, the origin stays.
                .bind("origin", fromOrEmpty(user.getOrigin(), String.class))
                .bind("updated", user.getUpdated())
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, user.getMetadata(), new TypeReference<>() {
                }), String.class))
                .bind("locked", user.isLocked())
                .fetch().rowsUpdated()
                // Debt 29: zero rows written = the resource is no longer there (or out of scope) → 404, not 200.
                .flatMap(NothingWrittenException.atLeastOne(user, () -> StandardErrorCodes.USER_NOT_FOUND.getError(user.getId())));
    }

    @Override
    public Mono<User> updateProfile(Tenant tenant, User user) {
        log.debug("Update profile of user {} on {}/{}", user.getId(), tenant.getName(), tenant.getId());
        // Security review of #1035: one's own record rewrote the WHOLE row read at the start of the request — a
        // lock set in the meantime by an administrator was erased. Here, the profile only; the rest is read back.
        return this.databaseClient
                .sql("""
                        update s_iam.user set
                        firstname = :firstname,
                        lastname = :lastname,
                        description = :description,
                        updated = :updated
                        where tenant_id = :tenant_id and id = :id
                        returning *
                        """)
                .bind("id", user.getId())
                .bind("tenant_id", tenant.getId())
                .bind("firstname", fromOrEmpty(user.getFirstname(), String.class))
                .bind("lastname", fromOrEmpty(user.getLastname(), String.class))
                .bind("description", fromOrEmpty(user.getDescription(), String.class))
                .bind("updated", user.getUpdated())
                .map(this.userMapper)
                .one()
                .switchIfEmpty(Mono.error(() -> new NothingWrittenException(StandardErrorCodes.USER_NOT_FOUND.getError(user.getId()))));
    }

    @Override
    public Mono<Void> deleteUserById(Tenant tenant, String id) {
        return this.databaseClient
                .sql("delete from s_iam.user where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("id", id)
                .fetch().rowsUpdated()
                // Debt 29: zero rows deleted = nothing happened → 404, not 202.
                .flatMap(NothingWrittenException.atLeastOne(() -> StandardErrorCodes.USER_NOT_FOUND.getError(id)))
                // Debt 17: their group memberships go with them.
                .then(this.databaseClient
                        .sql("delete from s_iam.group_member where tenant_id = :tenant_id and user_id = :id")
                        .bind("tenant_id", tenant.getId())
                        .bind("id", id)
                        .then())
                // ADR 0138: their personal tokens too.
                .then(this.databaseClient
                        .sql("delete from s_iam.personal_token where tenant_id = :tenant_id and user_id = :id")
                        .bind("tenant_id", tenant.getId())
                        .bind("id", id)
                        .then());
    }

    @Override
    public Mono<Void> deleteUsers(Tenant tenant) {
        return this.databaseClient
                .sql("delete from s_iam.user where tenant_id = :tenant_id ")
                .bind("tenant_id", tenant.getId())
                .then()
                .then(this.databaseClient
                        .sql("delete from s_iam.personal_token where tenant_id = :tenant_id")
                        .bind("tenant_id", tenant.getId())
                        .then());
    }


    @Transactional(readOnly = true)
    @Override
    public Flux<User> findUsers(Tenant tenant) {
        String sql = "select * from s_iam.user where tenant_id = :tenant_id";
        return this.databaseClient
                .sql(sql)
                .bind("tenant_id", tenant.getId())
                .map(this.userMapper)
                .all();
    }

    @Transactional(readOnly = true)
    public Mono<User> findUserById(Tenant tenant, String id) {
        return this.databaseClient
                .sql("select * from s_iam.user where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("id", id)
                .map(this.userMapper)
                .one();
    }

    @Transactional(readOnly = true)
    public Mono<User> findUserByUsername(Tenant tenant, String username) {
        return this.databaseClient
                .sql("select * from s_iam.user where tenant_id = :tenant_id and username = :username")
                .bind("tenant_id", tenant.getId())
                .bind("username", username)
                .map(this.userMapper)
                .one();
    }

    @Override
    public Mono<User> findUserByRemoteUserId(Tenant tenant, String remoteUserId) {
        return this.databaseClient
                .sql("select * from s_iam.user where tenant_id = :tenant_id and remote_user_id = :remote_user_id")
                .bind("tenant_id", tenant.getId())
                .bind("remote_user_id", remoteUserId)
                .map(this.userMapper)
                .one();
    }

    @Override
    public Flux<User> findUsersByRemoteUserIds(Tenant tenant, List<String> remoteUserIds) {
        if (remoteUserIds == null || remoteUserIds.isEmpty()) {
            // `in ()` is a SQL syntax error: a tenant without a Keycloak event returned 500 on its audit (2026-10-05)
            return Flux.empty();
        }
        return this.databaseClient
                .sql("select * from s_iam.user where tenant_id = :tenant_id and remote_user_id in (:remote_user_ids)")
                .bind("tenant_id", tenant.getId())
                .bind("remote_user_ids", remoteUserIds)
                .map(this.userMapper)
                .all();
    }

    @Transactional(readOnly = true)
    @Override
    public Flux<User> findUsersByIds(Tenant tenant, List<String> ids) {
        if (ids == null || ids.isEmpty()) {
            return Flux.empty();
        }
        return this.databaseClient
                .sql("select * from s_iam.user where tenant_id = :tenant_id and id = any(:ids)")
                .bind("tenant_id", tenant.getId())
                .bind("ids", ids.toArray(String[]::new))
                .map(this.userMapper)
                .all();
    }
}
