package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.example.addon.SampleDatabaseKind;
import graal.systems.core.InternalException;
import graal.systems.system.DataConnection;
import graal.systems.system.DatabaseKinds;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** ADR 0140: what a connection of a declared kind may carry. */
class DeclaredDatabaseKindValidationTest {

    private static final DatabaseKinds KINDS = new DatabaseKinds(List.of(SampleDatabaseKind.mariadb()));

    private static DataConnection connection() {
        DataConnection c = new DataConnection();
        c.setName("sales");
        c.setType(DataConnection.MODULE);
        c.setKind(SampleDatabaseKind.ID);
        c.setHost("db.example.com");
        c.setUsername("reader");
        c.setSecretId("secret-1");
        return c;
    }

    @Test
    @DisplayName("the port of the strongest mode is written on the connection; the kind is kept")
    void defaults() {
        DataConnection c = DataConnections.validate(connection(), KINDS);
        assertThat(c.getPort()).isEqualTo(3307);
        assertThat(c.getKind()).isEqualTo(SampleDatabaseKind.ID);
        DataConnection off = connection();
        off.setSslMode("DISABLE");
        assertThat(DataConnections.validate(off, KINDS).getPort()).isEqualTo(3306);
    }

    @Test
    @DisplayName("an unknown kind, a value that would add a setting, or an unknown mode is refused")
    void refused() {
        List<Consumer<DataConnection>> attacks = List.of(
                c -> c.setKind("other"), c -> c.setKind(null), c -> c.setKind("postgresql"),
                c -> c.setHost("db.example.com/x?a=1"), c -> c.setHost("a:3306"),
                c -> c.setDatabase("sales?allowLocalInfile=true"), c -> c.setSchema("x&sslMode=disable"),
                c -> c.setSslMode("off"));
        for (int i = 0; i < attacks.size(); i++) {
            DataConnection c = connection();
            attacks.get(i).accept(c);
            assertThatThrownBy(() -> DataConnections.validate(c, KINDS)).as("case %d", i)
                    .isInstanceOf(InternalException.class).hasMessageContaining("CONNECTION_INVALID");
        }
        for (String database : new String[]{"a&user=x", "a;b", "a/b", "a?x=y", "a,DATABASE=b", "a:b", "a%26user%3Dx", "a b", "a\nb",
                "a}", "{host}", "a#b", "a|b"}) {
            DataConnection named = connection();
            named.setDatabase(database);
            assertThatThrownBy(() -> DataConnections.validate(named, KINDS)).as("database %s", database)
                    .isInstanceOf(InternalException.class).hasMessageContaining("CONNECTION_INVALID");
            DataConnection schema = connection();
            schema.setSchema(database);
            assertThatThrownBy(() -> DataConnections.validate(schema, KINDS)).as("schema %s", database)
                    .isInstanceOf(InternalException.class);
        }
        for (String host : new String[]{"db.example.com:3306", "db.example.com,other", "user@db.example.com", "a&b", "[::1]:3306",
                "db.example.com%00", ""}) {
            DataConnection hosted = connection();
            hosted.setHost(host);
            assertThatThrownBy(() -> DataConnections.validate(hosted, KINDS)).as("host %s", host)
                    .isInstanceOf(InternalException.class);
        }
        DataConnection empty = connection();
        empty.setKind("  ");
        assertThatThrownBy(() -> DataConnections.validate(empty, KINDS)).as("empty kind").isInstanceOf(InternalException.class);
        assertThatThrownBy(() -> DataConnections.validate(connection())).as("no module installed")
                .isInstanceOf(InternalException.class);
    }
}
