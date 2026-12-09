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
 * 2026-10-03 : un verrou long (migration, VACUUM FULL…) ne fige plus l'API. Une requête qui attend un
 * verrou échoue en {@code lock_timeout} : 503 {@code DATABASE_BUSY}, vite ; les autres tables servent
 * normalement. Avant : la requête attendait sans limite en gardant sa connexion.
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
    @DisplayName("un VRAI pool, réglé par spring.r2dbc.pool.* ; ses sessions portent lock_timeout et statement_timeout")
    void sessionsCarryTheTimeouts() {
        // Avant le 2026-10-03 : la fabrique nue de l'URL, sans pool (une connexion par opération).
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
    @DisplayName("table verrouillée : 503 DATABASE_BUSY en ~lock_timeout, avec Retry-After ; une autre table sert normalement")
    void aLockedTableFailsFastAndOthersServe() throws Exception {
        try (Connection holder = FullContext.connection()) {
            holder.setAutoCommit(false);
            try (Statement statement = holder.createStatement()) {
                statement.execute("lock table s_system.project in access exclusive mode");
            }

            long start = System.nanoTime();
            EntityExchangeResult<String> locked = get("/api/v1/projects/c7-projet-a", "application/vnd.graal.systems.v1.project+json");
            Duration took = Duration.ofNanos(System.nanoTime() - start);
            assertThat(locked.getStatus().value()).as("table verrouillée : %s", locked.getResponseBody()).isEqualTo(503);
            assertThat(locked.getResponseBody()).contains("DATABASE_BUSY");
            assertThat(locked.getResponseHeaders().getFirst("Retry-After")).isEqualTo("5");
            // La référence de la requête, dans le corps ET l'en-tête : le traceId (obs/journaux-structures).
            assertThat(locked.getResponseHeaders().getFirst("X-Request-Id")).matches("[0-9a-f]{32}");
            assertThat(com.jayway.jsonpath.JsonPath.<String>read(locked.getResponseBody(), "$.traceId"))
                    .isEqualTo(locked.getResponseHeaders().getFirst("X-Request-Id"));
            assertThat(took).as("échoue vite, pas après une attente sans limite").isLessThan(Duration.ofSeconds(10));

            EntityExchangeResult<String> free = get("/api/v1/groups", "application/vnd.graal.systems.v1.group+json");
            assertThat(free.getStatus().value()).as("autre table, pendant le verrou : %s", free.getResponseBody()).isEqualTo(200);

            holder.rollback();
        }
        assertThat(get("/api/v1/projects/c7-projet-a", "application/vnd.graal.systems.v1.project+json").getStatus().value())
                .as("verrou levé").isEqualTo(200);
    }
}
