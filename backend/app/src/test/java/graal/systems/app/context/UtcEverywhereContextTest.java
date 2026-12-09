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
 * ADR 0031, étape 1 (2026-10-03) : les dates ne dépendent plus ni du fuseau de la JVM, ni de celui
 * du serveur.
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
    @DisplayName("une date relue par l'API reste la même heure UTC, même si la JVM passe en Europe/Paris")
    void decodingDoesNotDependOnTheJvmZone() {
        FullContext.sql("update s_system.project set created = '2026-01-15 12:00:00' where id = 'c7-projet-a'");
        TimeZone before = TimeZone.getDefault();
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Europe/Paris"));
            this.client.get().uri("/api/v1/projects/c7-projet-a")
                    .header("X-Tenant", FullContext.TENANT_A)
                    .header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, "sub-a"))
                    .accept(MediaType.parseMediaType("application/vnd.graal.systems.v1.project+json"))
                    .exchange()
                    .expectStatus().isOk()
                    .expectBody()
                    // Avant : relue dans le fuseau de la JVM, 11:00Z.
                    .jsonPath("$.created").value(created -> assertThat(String.valueOf(created)).startsWith("2026-01-15T12:00"));
        } finally {
            TimeZone.setDefault(before);
        }
    }

    @Test
    @DisplayName("un serveur réglé en Europe/Paris : les sessions JDBC et R2DBC de graal-api restent en UTC")
    void sessionsAreUtcWhateverTheServer() throws Exception {
        String role = FullContext.queryString("select current_user");
        FullContext.sql("alter role \"" + role + "\" set TimeZone = 'Europe/Paris'");
        TimeZone before = TimeZone.getDefault();
        try {
            assertThat(FullContext.queryString("select array_to_string(setconfig, ',') from pg_db_role_setting s join pg_roles r on r.oid = s.setrole where r.rolname = current_user"))
                    .as("le rôle impose Europe/Paris aux nouvelles sessions").contains("TimeZone=Europe/Paris");
            // Les deux pilotes envoient le fuseau de la JVM comme paramètre de session : la JVM passe
            // aussi en Europe/Paris, sinon le test ne discriminerait rien (mesuré sur main : vert).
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
