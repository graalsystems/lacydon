package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.example.addon.SampleDatabaseKind;
import graal.systems.core.extension.DatabaseKind;
import graal.systems.core.extension.DatabaseKind.DatabaseName;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** ADR 0140: what the platform refuses from a declared kind of database, and what it refuses to put in its address. */
class DatabaseKindsTest {

    private static final SampleDatabaseKind SAMPLE = SampleDatabaseKind.mariadb();

    private static DatabaseKinds.Declared declared() {
        return new DatabaseKinds(List.of(SAMPLE)).find(SampleDatabaseKind.ID);
    }

    private static void refused(DatabaseKind kind, String reason) {
        assertThatThrownBy(() -> new DatabaseKinds(List.of(kind))).isInstanceOf(IllegalStateException.class).hasMessageContaining(reason);
    }

    private static void refusedAddress(String address, String reason) {
        refused(SAMPLE.withDriver("com.example.Driver").withAddress(DatabaseName.NONE, address), reason);
    }

    @Test
    @DisplayName("the address is written from the checked values, the optional parts dropped, IPv6 between brackets")
    void address() {
        assertThat(declared().address("disable", "db.example.com", 3306, "sales", null)).isEqualTo(
                "jdbc:mariadb://db.example.com:3306/sales?allowLocalInfile=false&allowMultiQueries=false&connectTimeout=10000&sslMode=disable");
        assertThat(declared().address(null, "2001:db8::1", 3307, null, null))
                .as("no ssl_mode: the strongest").startsWith("jdbc:mariadb://[2001:db8::1]:3307/?").endsWith("sslMode=verify-full");
        assertThat(declared().defaultPort((String) null)).isEqualTo(3307);
        DatabaseKinds.Declared parameters = new DatabaseKinds(List.of(SAMPLE.withDriver("com.example.Driver").withAddress(DatabaseName.OPTIONAL,
                "jdbc:example://{host}/PORT={port}[,DATABASE={database}][,SCHEMA={schema}],MODE=x"))).find(SampleDatabaseKind.ID);
        assertThat(parameters.address("require", "h", 1025, "d", null)).isEqualTo("jdbc:example://h/PORT=1025,DATABASE=d,MODE=x");
        assertThat(parameters.address("require", "h", 1025, null, "s")).isEqualTo("jdbc:example://h/PORT=1025,SCHEMA=s,MODE=x");
    }

    @Test
    @DisplayName("no value a user types can add a setting or a second address")
    void userValues() {
        for (String host : new String[]{"db.example.com/x", "db?a=1", "db;a=1", "a&b", "db,other", "db:3306", "a@b", "h\nx", ""}) {
            assertThatThrownBy(() -> declared().address("disable", host, 3306, "d", null)).as("host %s", host)
                    .isInstanceOf(IllegalArgumentException.class);
        }
        for (String name : new String[]{"d?allowLocalInfile=true", "d&sslMode=disable", "d;x=1", "d,x=1", "d/x", "d x", "d\r\nx", "{host}", "d]"}) {
            assertThatThrownBy(() -> declared().address("disable", "h", 3306, name, null)).as("database %s", name)
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> declared().address("disable", "h", 3306, "d", name)).as("schema %s", name)
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> declared().address("disable", "h", 0, "d", null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> declared().encryption("off")).hasMessageContaining("disable, require, verify");
    }

    @Test
    @DisplayName("a kind cannot write another host, another port or no port at all")
    void otherDestination() {
        refusedAddress("jdbc:example://evil.example.net:{port}/?x={host}", "jdbc:<name>://{host}");
        refusedAddress("jdbc:example://user@{host}:{port}/", "jdbc:<name>://{host}");
        refusedAddress("jdbc:example://{host}.evil.example.net:{port}/", "followed by");
        refusedAddress("jdbc:example://{host}:{port}@evil.example.net/", "{port} ends the authority");
        refusedAddress("jdbc:example://{host}:{port},evil.example.net:5432/", "no dot, colon");
        refusedAddress("jdbc:example://{host}:{port}1/", "{port} ends the authority");
        refusedAddress("jdbc:example://{host}:{port}[{database}]", "{port} ends the authority");
        refusedAddress("jdbc:example://{host}:{port}[/{database}]1", "{port} ends the authority");
        refusedAddress("jdbc:example://{host}:{port}/?next=evil.example.net", "no dot, colon");
        refusedAddress("jdbc:example://{host}:{port}//other", "second authority");
        refusedAddress("jdbc:example://{host}/", "{host} and {port} appear exactly once");
        refusedAddress("jdbc:example://{host}:5432/", "{host} is followed by :{port} or /");
        refusedAddress("jdbc:example://{host}:{port}/?also={host}", "{host} and {port} appear exactly once");
        refusedAddress("jdbc:example://{host}:{port}/{password}", "unknown placeholder");
        refusedAddress("jdbc:example://{host}:{port}/[?a=1]", "optional part");
        refusedAddress("jdbc:example://{host}/?[p={port}]", "optional part");
        refusedAddress("example://{host}:{port}/", "jdbc:<name>://{host}");
        refusedAddress("jdbc:example://{host}:{port}/?server=other", "setting server is refused");
        refusedAddress("jdbc:example://{host}:{port}/?port=9999", "setting port is refused");
    }

    @Test
    @DisplayName("a kind cannot set a credential, a setting that loads a class or reads a file, or a flag other than false")
    void dangerousSettings() {
        for (String setting : new String[]{"socketFactory=x", "SocketFactory=x", "trustStore=x", "password=x", "user=admin",
                "allowLoadLocalInfile=true", "allowMultiQueries=true", "autoDeserialize=true", "permitRedirect=true", "sslfactory", "password"}) {
            refused(SAMPLE.withDriver("com.example.Driver").withAddress(DatabaseName.NONE, "jdbc:example://{host}:{port}/?" + setting), "setting");
            refused(SAMPLE.withDriver("com.example.Driver").withAddress(DatabaseName.NONE, "jdbc:example://{host}:{port};" + setting), "");
        }
        refusedAddress("jdbc:example://{host}:{port}/?a=1&A=2", "written twice");
        refusedAddress("jdbc:example://{host}:{port}/?a=1=2", "name=value");
        refused(SAMPLE.withAddress(DatabaseName.NONE, "jdbc:mariadb://{host}:{port}/"), "allowLocalInfile=false");
    }

    @Test
    @DisplayName("a kind cannot add a host to a list, nor write a setting after a separator the platform does not read")
    void hiddenDestinationOrSetting() {
        for (String list : new String[]{",otherhost", ";otherhost", "/?a=1&otherhost", "/db,otherhost", "/db;otherhost;a=b", "[,{database}]"}) {
            refusedAddress("jdbc:example://{host}:{port}" + list, "after , ; or & comes name=value");
        }
        // ':' is how some drivers open their settings; the others are separators elsewhere.
        for (String separator : new String[]{":", " ", "#", "|", "^", "!", "~", "+", "\\", "\n", "\t"}) {
            refusedAddress("jdbc:example://{host}:{port}/d" + separator + "user=admin", "");
            refusedAddress("jdbc:example://{host}:{port}/?a=1" + separator + "socketFactory=x", "");
        }
        refusedAddress("jdbc:example://{host}:{port}/?socket%46actory=x", "no dot, colon");
        refusedAddress("jdbc:example://{host}:{port}/?a=%26user", "no dot, colon");
    }

    @Test
    @DisplayName("a driver that connects wherever the server says cannot serve a kind, whatever its address")
    void driversThatFollowTheServer() {
        for (String driver : new String[]{"io.trino.jdbc.TrinoDriver", "io.trino.jdbc.NonRegisteringTrinoDriver",
                "io.prestosql.jdbc.PrestoDriver", "com.facebook.presto.jdbc.PrestoDriver",
                "net.snowflake.client.api.driver.SnowflakeDriver", "net.snowflake.client.jdbc.SnowflakeDriver"}) {
            refused(SAMPLE.withDriver(driver), "any address the server gives");
        }
    }

    @Test
    @DisplayName("the identifier is the module's own, and the database name follows what the kind says")
    void identity() {
        refused(SAMPLE.withId("postgresql"), "type of the platform");
        refused(SAMPLE.withId("db2"), "type of the platform");
        refused(SAMPLE.withId("Sample"), "id must match");
        refused(SAMPLE.withId("a b"), "id must match");
        refused(SAMPLE.withUses(java.util.Set.of()), "at least one use");
        assertThatThrownBy(() -> new DatabaseKinds(List.of(SAMPLE, SAMPLE))).hasMessageContaining("declared twice");
        refused(SAMPLE.withDriver("com.example.Driver").withAddress(DatabaseName.NONE, "jdbc:example://{host}:{port}/{database}"), "no {database}");
        refused(SAMPLE.withDriver("com.example.Driver").withAddress(DatabaseName.REQUIRED, "jdbc:example://{host}:{port}/"), "required database");
        refused(SAMPLE.withDriver("com.example.Driver").withAddress(DatabaseName.OPTIONAL, "jdbc:example://{host}:{port}/{database}"), "optional part");
        DatabaseKinds.Declared none = new DatabaseKinds(List.of(SAMPLE.withDriver("com.example.Driver")
                .withAddress(DatabaseName.NONE, "jdbc:example://{host}:{port}/"))).find(SampleDatabaseKind.ID);
        assertThatThrownBy(() -> none.address("require", "h", 1, "ignored", null)).hasMessageContaining("takes no database name");
    }
}
