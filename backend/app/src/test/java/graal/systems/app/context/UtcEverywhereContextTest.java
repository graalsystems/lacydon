package graal.systems.app.context;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.jdbc.cluster.JdbcConnections;
import io.r2dbc.pool.ConnectionPool;
import io.r2dbc.spi.ConnectionFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import reactor.core.publisher.Mono;

import java.sql.Connection;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.TimeZone;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR 0031, step 1 (2026-10-03): dates no longer depend on the time zone of the JVM, nor on that
 * of the server.
 */
class UtcEverywhereContextTest extends FullContextTest {

    @Autowired
    JdbcConnections replicaJdbcConnections;

    @Autowired
    ConnectionFactory connectionFactory;

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
    }

    @Test
    @DisplayName("a date read back through the API stays the same UTC time, even if the JVM switches to Europe/Paris")
    void decodingDoesNotDependOnTheJvmZone() {
        FullContext.sql("update s_system.project set created = '2026-01-15 12:00:00' where id = 'c7-project-a'");
        TimeZone before = TimeZone.getDefault();
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Europe/Paris"));
            this.client.get().uri("/api/v1/projects/c7-project-a")
                    .header("X-Tenant", FullContext.TENANT_A)
                    .header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, "sub-a"))
                    .accept(MediaType.parseMediaType("application/vnd.graal.systems.v1.project+json"))
                    .exchange()
                    .expectStatus().isOk()
                    .expectBody()
                    // Before: reread in the JVM time zone, 11:00Z.
                    .jsonPath("$.created").value(created -> assertThat(String.valueOf(created)).startsWith("2026-01-15T12:00"));
        } finally {
            TimeZone.setDefault(before);
        }
    }

    @Test
    @DisplayName("a server set to Europe/Paris: graal-api's JDBC and R2DBC sessions stay in UTC")
    void sessionsAreUtcWhateverTheServer() throws Exception {
        String role = FullContext.queryString("select current_user");
        FullContext.sql("alter role \"" + role + "\" set TimeZone = 'Europe/Paris'");
        TimeZone before = TimeZone.getDefault();
        try {
            assertThat(FullContext.queryString("select array_to_string(setconfig, ',') from pg_db_role_setting s join pg_roles r on r.oid = s.setrole where r.rolname = current_user"))
                    .as("the role imposes Europe/Paris on new sessions").contains("TimeZone=Europe/Paris");
            // Both drivers send the JVM time zone as a session parameter: the JVM also switches
            // to Europe/Paris, otherwise the test would discriminate nothing (measured on main: green).
            TimeZone.setDefault(TimeZone.getTimeZone("Europe/Paris"));

            try (Connection jdbc = this.replicaJdbcConnections.open(); ResultSet rs = jdbc.createStatement().executeQuery("show timezone")) {
                rs.next();
                assertThat(rs.getString(1)).as("JDBC (ReplicaBus, LeaderElection)").isEqualTo("UTC");
            }

            ConnectionFactory fresh = this.connectionFactory instanceof ConnectionPool pool ? pool.unwrap() : this.connectionFactory;
            String r2dbc = Mono.usingWhen(Mono.from(fresh.create()),
                            c -> Mono.from(c.createStatement("show timezone").execute())
                                    .flatMap(result -> Mono.from(result.map((row, meta) -> row.get(0, String.class)))),
                            c -> Mono.from(c.close()))
                    .block(Duration.ofSeconds(10));
            assertThat(r2dbc).as("R2DBC").isEqualTo("UTC");
        } finally {
            TimeZone.setDefault(before);
            FullContext.sql("alter role \"" + role + "\" reset TimeZone");
        }
    }
}
