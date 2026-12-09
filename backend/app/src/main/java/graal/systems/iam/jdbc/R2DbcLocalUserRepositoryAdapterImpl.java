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
     * Ce que {@code s_iam.user.password} porte, pour TOUT utilisateur. Jusqu'au 2026-10-02 la création
     * y écrivait le mot de passe reçu, EN CLAIR (l'adaptateur Keycloak rend l'utilisateur tel qu'il
     * l'a reçu) ; mesuré sur dev : 2 lignes sur 2. Rien ne relit cette colonne pour authentifier.
     * Purge des lignes d'avant : changelog {@code iam-updates-1.0-mot-de-passe}.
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
                // Le mot de passe vit dans Keycloak, et là seulement : la colonne ne porte que le masque.
                .bind("password", STORED_PASSWORD)
                .bind("created", user.getCreated())
                .bind("updated", user.getUpdated())
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, user.getMetadata(), new TypeReference<>() {
                }), String.class))
                .bind("locked", user.isLocked())
                // Dette 29 (2026-10-02) : sur conflit, la ligne existante garde SON id ; rendre l'objet
                // en mémoire donnait l'UUID tiré par l'appelant, qui ne désigne aucune ligne.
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
                // ADR 0121 : l'adoption d'un compte par SCIM pose `origin = scim` ; absente, l'origine reste.
                .bind("origin", fromOrEmpty(user.getOrigin(), String.class))
                .bind("updated", user.getUpdated())
                .bind("metadata", fromOrEmpty(JsonUtils.toJson(this.objectMapper, user.getMetadata(), new TypeReference<>() {
                }), String.class))
                .bind("locked", user.isLocked())
                .fetch().rowsUpdated()
                // Dette 29 : zéro ligne écrite = la ressource n'est plus là (ou hors périmètre) → 404, pas 200.
                .flatMap(NothingWrittenException.atLeastOne(user, () -> StandardErrorCodes.USER_NOT_FOUND.getError(user.getId())));
    }

    @Override
    public Mono<User> updateProfile(Tenant tenant, User user) {
        log.debug("Update profile of user {} on {}/{}", user.getId(), tenant.getName(), tenant.getId());
        // Revue sécurité de #1035 : sa propre fiche réécrivait TOUTE la ligne lue au début de la requête — un
        // verrouillage posé entre-temps par un administrateur était effacé. Ici, le profil seul ; le reste est relu.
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
                // Dette 29 : zéro ligne supprimée = rien n'a eu lieu → 404, pas 202.
                .flatMap(NothingWrittenException.atLeastOne(() -> StandardErrorCodes.USER_NOT_FOUND.getError(id)))
                // Dette 17 : ses appartenances aux groupes partent avec lui.
                .then(this.databaseClient
                        .sql("delete from s_iam.group_member where tenant_id = :tenant_id and user_id = :id")
                        .bind("tenant_id", tenant.getId())
                        .bind("id", id)
                        .then());
    }

    @Override
    public Mono<Void> deleteUsers(Tenant tenant) {
        return this.databaseClient
                .sql("delete from s_iam.user where tenant_id = :tenant_id ")
                .bind("tenant_id", tenant.getId())
                .then();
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
            // `in ()` est une erreur de syntaxe SQL : un locataire sans événement Keycloak rendait 500 sur son audit (2026-10-05)
            return Flux.empty();
        }
        return this.databaseClient
                .sql("select * from s_iam.user where tenant_id = :tenant_id and remote_user_id in (:remote_user_ids)")
                .bind("tenant_id", tenant.getId())
                .bind("remote_user_ids", remoteUserIds)
                .map(this.userMapper)
                .all();
    }
}
