package graal.systems.app.jdbc;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.liquibase.GraalMigrations;
import graal.systems.jdbc.cluster.ReplicaTestDatabase;
import graal.systems.system.yarn.YarnApplicationStates;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.DefaultResourceLoader;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR 0054, phase 2 : l'état d'une application YARN répartie ({@code s_system.yarn_application_state}, changelog
 * {@code job-updates-l12-yarn-state}) contre un vrai PostgreSQL migré par Liquibase — la ligne naît à la soumission
 * (locataire, job, run), le pont réécrit l'état, une application jamais soumise n'en reçoit pas.
 */
class YarnApplicationStatesTest {

    private static ReplicaTestDatabase db;

    @BeforeAll
    static void migrate() throws Exception {
        db = ReplicaTestDatabase.create("yarn_state");
        GraalMigrations migrations = new GraalMigrations(db.dataSource(), "graal", Map.of());
        migrations.setResourceLoader(new DefaultResourceLoader());
        migrations.afterPropertiesSet();
    }

    @Test
    @DisplayName("créée à la soumission, réécrite par le pont, relue ; inconnue : rien d'écrit ; la soumission ne réattribue pas")
    void stateLifecycle() {
        YarnApplicationStates states = new YarnApplicationStates(db.newDatabaseClient());
        assertThat(states.save("application_9_0001", "{\"x\":1}").block()).as("jamais soumise").isFalse();
        states.create("application_9_0001", "t-a", "job-1", "run-1").block();
        assertThat(states.find("application_9_0001").block().state()).isNull();
        assertThat(states.save("application_9_0001", "{\"x\":2}").block()).isTrue();
        YarnApplicationStates.Row row = states.find("application_9_0001").block();
        assertThat(row.state()).isEqualTo("{\"x\":2}");
        assertThat(row.tenantId()).isEqualTo("t-a");
        assertThat(row.runId()).isEqualTo("run-1");
        states.create("application_9_0001", "t-b", "job-2", "run-2").block();
        assertThat(states.find("application_9_0001").block().tenantId()).as("pas de réattribution").isEqualTo("t-a");
        assertThat(states.find("application_9_9999").block()).isNull();
    }
}
