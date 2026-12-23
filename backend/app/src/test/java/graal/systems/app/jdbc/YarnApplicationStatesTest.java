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
 * ADR 0054, phase 2: the state of a distributed YARN application ({@code s_system.yarn_application_state},
 * changelog {@code job-updates-l12-yarn-state}) against a real PostgreSQL migrated by Liquibase — the row is
 * born at submission (tenant, job, run), the bridge rewrites the state, an application never submitted does
 * not get one.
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
    @DisplayName("created on submission, rewritten by the bridge, read back; unknown: nothing written; submission does not reassign")
    void stateLifecycle() {
        YarnApplicationStates states = new YarnApplicationStates(db.newDatabaseClient());
        assertThat(states.save("application_9_0001", "{\"x\":1}").block()).as("never submitted").isFalse();
        states.create("application_9_0001", "t-a", "job-1", "run-1").block();
        assertThat(states.find("application_9_0001").block().state()).isNull();
        assertThat(states.save("application_9_0001", "{\"x\":2}").block()).isTrue();
        YarnApplicationStates.Row row = states.find("application_9_0001").block();
        assertThat(row.state()).isEqualTo("{\"x\":2}");
        assertThat(row.tenantId()).isEqualTo("t-a");
        assertThat(row.runId()).isEqualTo("run-1");
        states.create("application_9_0001", "t-b", "job-2", "run-2").block();
        assertThat(states.find("application_9_0001").block().tenantId()).as("no reassignment").isEqualTo("t-a");
        assertThat(states.find("application_9_9999").block()).isNull();
    }
}
