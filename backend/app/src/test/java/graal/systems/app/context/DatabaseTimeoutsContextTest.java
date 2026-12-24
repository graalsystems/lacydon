package graal.systems.app.context;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.reactive.server.EntityExchangeResult;

import java.sql.Connection;
import java.sql.Statement;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 2026-10-03: a long lock (migration, VACUUM FULL…) no longer freezes the API. A query that waits for a
 * lock fails with {@code lock_timeout}: 503 {@code DATABASE_BUSY}, quickly; the other tables are served
 * normally. Before: the query waited without limit while keeping its connection.
 */
@TestPropertySource(properties = "graal.db.lock-timeout=1s")
class DatabaseTimeoutsContextTest extends FullContextTest {

    @org.springframework.beans.factory.annotation.Autowired
    io.r2dbc.spi.ConnectionFactory connectionFactory;

    private String setting(String name) {
        io.r2dbc.spi.ConnectionFactory fresh = this.connectionFactory instanceof io.r2dbc.pool.ConnectionPool pool ? pool.unwrap() : this.connectionFactory;
        return reactor.core.publisher.Mono.usingWhen(reactor.core.publisher.Mono.from(fresh.create()),
                        c -> reactor.core.publisher.Mono.from(c.createStatement("select current_setting('" + name + "')").execute())
                                .flatMap(r -> reactor.core.publisher.Mono.from(r.map((row, meta) -> row.get(0, String.class)))),
                        c -> reactor.core.publisher.Mono.from(c.close()))
                .block(Duration.ofSeconds(10));
    }

    @Test
    @DisplayName("a REAL pool, configured by spring.r2dbc.pool.*; its sessions carry lock_timeout and statement_timeout")
    void sessionsCarryTheTimeouts() {
        // Before 2026-10-03: the bare factory of the URL, without pool (one connection per operation).
        assertThat(this.connectionFactory).isInstanceOf(io.r2dbc.pool.ConnectionPool.class);
        assertThat(setting("lock_timeout")).isEqualTo("1s");
        assertThat(setting("statement_timeout")).isEqualTo("30s");
        assertThat(setting("TimeZone")).isEqualTo("UTC");
    }

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
    }

    private EntityExchangeResult<String> get(String uri, String media) {
        return this.client.get().uri(uri)
                .header("X-Tenant", FullContext.TENANT_A)
                .header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, "sub-a"))
                .accept(MediaType.parseMediaType(media))
                .exchange().expectBody(String.class).returnResult();
    }

    @Test
    @DisplayName("locked table: 503 DATABASE_BUSY within ~lock_timeout, with Retry-After; another table is served normally")
    void aLockedTableFailsFastAndOthersServe() throws Exception {
        try (Connection holder = FullContext.connection()) {
            holder.setAutoCommit(false);
            try (Statement statement = holder.createStatement()) {
                statement.execute("lock table s_system.project in access exclusive mode");
            }

            long start = System.nanoTime();
            EntityExchangeResult<String> locked = get("/api/v1/projects/c7-project-a", "application/vnd.graal.systems.v1.project+json");
            Duration took = Duration.ofNanos(System.nanoTime() - start);
            assertThat(locked.getStatus().value()).as("locked table: %s", locked.getResponseBody()).isEqualTo(503);
            assertThat(locked.getResponseBody()).contains("DATABASE_BUSY");
            assertThat(locked.getResponseHeaders().getFirst("Retry-After")).isEqualTo("5");
            // The request reference, in the body AND the header: the traceId (obs/logs-structures).
            assertThat(locked.getResponseHeaders().getFirst("X-Request-Id")).matches("[0-9a-f]{32}");
            assertThat(com.jayway.jsonpath.JsonPath.<String>read(locked.getResponseBody(), "$.traceId"))
                    .isEqualTo(locked.getResponseHeaders().getFirst("X-Request-Id"));
            assertThat(took).as("fails fast, not after an unbounded wait").isLessThan(Duration.ofSeconds(10));

            EntityExchangeResult<String> free = get("/api/v1/groups", "application/vnd.graal.systems.v1.group+json");
            assertThat(free.getStatus().value()).as("other table, during the lock: %s", free.getResponseBody()).isEqualTo(200);

            holder.rollback();
        }
        assertThat(get("/api/v1/projects/c7-project-a", "application/vnd.graal.systems.v1.project+json").getStatus().value())
                .as("lock released").isEqualTo(200);
    }
}
