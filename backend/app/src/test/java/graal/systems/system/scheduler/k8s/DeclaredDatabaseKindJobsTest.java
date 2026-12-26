package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.example.addon.SampleDatabaseKind;
import graal.systems.core.extension.DatabaseKind.Use;
import graal.systems.system.ConnectionBinding;
import graal.systems.system.DataConnection;
import graal.systems.system.DatabaseKinds;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** ADR 0140: what a run receives for a connection of a declared kind. */
class DeclaredDatabaseKindJobsTest {

    private static final DatabaseKinds KINDS = new DatabaseKinds(List.of(SampleDatabaseKind.mariadb()));
    private static final String ADDRESS = "jdbc:mariadb://db.example.com:3306/sales?allowLocalInfile=false&allowMultiQueries=false"
            + "&connectTimeout=10000&sslMode=trust";

    private static DataConnection connection() {
        DataConnection c = new DataConnection();
        c.setId("cnx-1");
        c.setType(DataConnection.MODULE);
        c.setKind(SampleDatabaseKind.ID);
        c.setHost("db.example.com");
        c.setPort(3306);
        c.setDatabase("sales");
        c.setUsername("reader");
        c.setSslMode("require");
        return c;
    }

    @Test
    @DisplayName("the JDBC address, the coordinates and the password; no address of a made-up scheme")
    void variables() {
        Map<String, String> variables = ConnectionBindings.databaseVariables(new ConnectionBinding("cnx-1", "source", "SRC"),
                        connection(), "xxxxxxxx", null, KINDS)
                .stream().collect(Collectors.toMap(ConnectionBindings.Variable::name, ConnectionBindings.Variable::value));
        assertThat(variables).containsEntry("SRC_TYPE", SampleDatabaseKind.ID).containsEntry("SRC_JDBC_URL", ADDRESS)
                .containsEntry("SRC_PASSWORD", "xxxxxxxx").containsEntry("SRC_USER", "reader")
                .doesNotContainKeys("SRC_URL", "SRC_CREDENTIALS");
        assertThat(SqoopConnections.jdbcUrl(connection(), KINDS)).isEqualTo(ADDRESS);
    }

    @Test
    @DisplayName("refused when no module declares the kind, or when the kind is not offered to jobs")
    void refused() {
        assertThatThrownBy(() -> SqoopConnections.jdbcUrl(connection(), DatabaseKinds.NONE))
                .isInstanceOf(IllegalArgumentException.class).hasMessage(DatabaseKinds.unknown(SampleDatabaseKind.ID));
        DatabaseKinds noJobs = new DatabaseKinds(List.of(SampleDatabaseKind.mariadb().withUses(EnumSet.of(Use.TEST))));
        assertThatThrownBy(() -> SqoopConnections.jdbcUrl(connection(), noJobs)).hasMessageContaining("not offered to jobs");
    }
}
