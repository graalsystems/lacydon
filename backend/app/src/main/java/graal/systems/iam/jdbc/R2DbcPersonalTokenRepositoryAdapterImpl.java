/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

package graal.systems.iam.jdbc;

import graal.systems.core.Tenant;
import graal.systems.iam.PersonalToken;
import graal.systems.iam.adapter.PersonalTokenRepositoryAdapter;
import io.r2dbc.spi.Readable;
import lombok.RequiredArgsConstructor;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.Set;

@Service
@RequiredArgsConstructor
public class R2DbcPersonalTokenRepositoryAdapterImpl implements PersonalTokenRepositoryAdapter {

    private static final int LIST_MAX = 200;

    private static final String COLUMNS = "tenant_id, id, user_id, remote_user_id, name, scopes, secret_hash, last_four, "
            + "created, expires, revoked, revoked_by, last_used";

    private final DatabaseClient databaseClient;

    @Override
    @Transactional
    public Mono<Boolean> createIfFewer(PersonalToken token, int maxLiving) {
        // The advisory lock serializes the creations of one person until COMMIT; the share lock on their row makes a
        // concurrent deletion of the person wait, so that the erasure of their tokens that follows it sees this one.
        return this.databaseClient.sql("select pg_advisory_xact_lock(hashtextextended(:key, 0))")
                .bind("key", "personal-token/" + token.tenantId() + "/" + token.userId())
                .map(row -> 1).one()
                .then(this.databaseClient.sql("select id from s_iam.\"user\" where tenant_id = :tenant_id and id = :user_id for share")
                        .bind("tenant_id", token.tenantId())
                        .bind("user_id", token.userId())
                        .map(row -> 1).first())
                .flatMap(owner -> this.databaseClient.sql("""
                                select count(*) from s_iam.personal_token
                                where tenant_id = :tenant_id and user_id = :user_id and revoked is null and expires > :now
                                """)
                        .bind("tenant_id", token.tenantId())
                        .bind("user_id", token.userId())
                        .bind("now", token.created())
                        .map(row -> row.get(0, Long.class)).one())
                .flatMap(living -> living >= maxLiving ? Mono.just(false) : insert(token).thenReturn(true))
                .defaultIfEmpty(false);
    }

    private Mono<Void> insert(PersonalToken token) {
        return this.databaseClient.sql("""
                        insert into s_iam.personal_token(tenant_id, id, user_id, remote_user_id, name, scopes, secret_hash, last_four, created, expires)
                        values (:tenant_id, :id, :user_id, :remote_user_id, :name, :scopes, :secret_hash, :last_four, :created, :expires)
                        """)
                .bind("tenant_id", token.tenantId())
                .bind("id", token.id())
                .bind("user_id", token.userId())
                .bind("remote_user_id", token.remoteUserId())
                .bind("name", token.name())
                .bind("scopes", String.join(" ", token.scopes()))
                .bind("secret_hash", token.secretHash())
                .bind("last_four", token.lastFour())
                .bind("created", token.created())
                .bind("expires", token.expires())
                .then();
    }

    @Override
    public Mono<PersonalToken> find(Tenant tenant, String tokenId) {
        return this.databaseClient.sql("select " + COLUMNS + " from s_iam.personal_token where tenant_id = :tenant_id and id = :id")
                .bind("tenant_id", tenant.getId())
                .bind("id", tokenId)
                .map(R2DbcPersonalTokenRepositoryAdapterImpl::read)
                .one();
    }

    @Override
    public Flux<PersonalToken> findOfUser(Tenant tenant, String userId, Instant now) {
        return this.databaseClient.sql("select " + COLUMNS + " from s_iam.personal_token where tenant_id = :tenant_id and user_id = :user_id "
                        + "order by (revoked is null and expires > :now) desc, created desc limit " + LIST_MAX)
                .bind("tenant_id", tenant.getId())
                .bind("user_id", userId)
                .bind("now", now)
                .map(R2DbcPersonalTokenRepositoryAdapterImpl::read)
                .all();
    }

    @Override
    public Mono<Void> revoke(Tenant tenant, String userId, String tokenId, Instant now, String revokedBy) {
        return this.databaseClient.sql("""
                        update s_iam.personal_token set revoked = :now, revoked_by = :revoked_by
                        where tenant_id = :tenant_id and user_id = :user_id and id = :id and revoked is null
                        """)
                .bind("now", now)
                .bind("revoked_by", revokedBy)
                .bind("tenant_id", tenant.getId())
                .bind("user_id", userId)
                .bind("id", tokenId)
                .then();
    }

    @Override
    public Mono<Void> touch(Tenant tenant, String tokenId, Instant now, Instant notAfter) {
        return this.databaseClient.sql("""
                        update s_iam.personal_token set last_used = :now
                        where tenant_id = :tenant_id and id = :id and (last_used is null or last_used <= :not_after)
                        """)
                .bind("now", now)
                .bind("tenant_id", tenant.getId())
                .bind("id", tokenId)
                .bind("not_after", notAfter)
                .then();
    }

    private static PersonalToken read(Readable row) {
        return new PersonalToken(row.get("tenant_id", String.class), row.get("id", String.class), row.get("user_id", String.class),
                row.get("remote_user_id", String.class), row.get("name", String.class),
                Set.of(row.get("scopes", String.class).split(" ")), row.get("secret_hash", String.class),
                row.get("last_four", String.class), row.get("created", Instant.class), row.get("expires", Instant.class),
                row.get("revoked", Instant.class), row.get("revoked_by", String.class), row.get("last_used", Instant.class));
    }
}
