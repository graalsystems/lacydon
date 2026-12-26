package graal.systems.system.sql;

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
import graal.systems.core.Secret;
import graal.systems.core.Tenant;
import graal.systems.system.ConnectionInspection;
import graal.systems.system.ConnectionTestResult;
import graal.systems.system.DataConnection;
import graal.systems.system.DataWarehouse;
import graal.systems.system.DataWarehouseQueryResult;
import graal.systems.system.DatabaseKinds;
import graal.systems.system.ModuleOptions;
import graal.systems.system.domain.sql.ReadOnlySqlClassifier;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.mariadb.MariaDBContainer;
import org.testcontainers.utility.DockerImageName;

import java.net.NetworkInterface;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.Base64;
import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR 0140, against a real database: a declared kind (the sample one, over MariaDB) goes through test, tables,
 * preview and warehouse queries, on the production path. The server is reached at a private address of the
 * workstation, opened like an operator would ({@code graal.connections.allowed-cidrs}).
 */
@org.testcontainers.junit.jupiter.Testcontainers(disabledWithoutDocker = true)
class DeclaredDatabaseKindContainersTest {

    private static final DatabaseKinds KINDS = new DatabaseKinds(List.of(SampleDatabaseKind.mariadb()));

    @Test
    @DisplayName("MariaDB 11.4 through a declared kind: test, tables, preview, SELECT, SHOW TABLES, SHOW COLUMNS")
    void declaredKind() throws Exception {
        try (MariaDBContainer db = new MariaDBContainer(DockerImageName.parse("mariadb:11.4"))) {
            db.start();
            try (java.sql.Connection c = DriverManager.getConnection(db.getJdbcUrl(), db.getUsername(), db.getPassword());
                 Statement s = c.createStatement()) {
                s.execute("create table items(id int, name varchar(50))");
                s.execute("insert into items values (1, 'pen'), (2, 'pad'), (3, 'ink')");
            }
            String host = privateAddress();
            int port = db.getMappedPort(3306);

            DataConnection connection = new DataConnection();
            connection.setId("cnx-1");
            connection.setType(DataConnection.MODULE);
            connection.setKind(SampleDatabaseKind.ID);
            connection.setHost(host);
            connection.setPort(port);
            connection.setDatabase(db.getDatabaseName());
            connection.setUsername(db.getUsername());
            connection.setSslMode("disable");

            JdbcConnectionProbe probe = new JdbcConnectionProbe();
            probe.setDatabaseKinds(KINDS);
            assertThatThrownBy(() -> probe.inspect(connection, db.getPassword(), null, 10))
                    .as("without the operator's exception").isInstanceOf(InternalException.class);
            probe.setAllowedCidrs(host + "/32");
            ConnectionTestResult test = probe.test(connection, db.getPassword());
            assertThat(test.isOk()).as(test.getMessage()).isTrue();
            assertThat(test.getServer()).containsIgnoringCase("MariaDB");
            assertThat(probe.test(connection, "wrong-password").isOk()).isFalse();
            assertThat(probe.inspect(connection, db.getPassword(), null, 20).getObjects())
                    .extracting(o -> o.getName()).anyMatch(n -> n.endsWith("items"));
            ConnectionInspection preview = probe.inspect(connection, db.getPassword(), "items", 2);
            assertThat(preview.getColumns()).extracting(col -> col.getName()).containsExactly("id", "name");
            assertThat(preview.getRows()).hasSize(2);

            ModuleOptions options = new ModuleOptions();
            options.setKind(SampleDatabaseKind.ID);
            options.setHost(host);
            options.setPort(port);
            options.setDatabase(db.getDatabaseName());
            options.setSslMode("disable");
            DataWarehouse dw = new DataWarehouse();
            dw.setId("dw-1");
            dw.setType("external");
            dw.setOptions(options);
            dw.setUsername(db.getUsername());
            JdbcDataWarehouseSqlAdapter adapter = new JdbcDataWarehouseSqlAdapter("", "", "", "iceberg", "", "graal-api", "trino", 30);
            adapter.setDatabaseKinds(KINDS);
            adapter.setAllowedCidrs(host + "/32");
            assertThat(query(adapter, dw, db.getPassword(), "SELECT name FROM items ORDER BY id").getRows())
                    .extracting(r -> String.valueOf(r.get(0))).containsExactly("pen", "pad", "ink");
            assertThat(query(adapter, dw, db.getPassword(), "SHOW TABLES").getRows())
                    .extracting(r -> String.valueOf(r.get(0))).contains("items");
            assertThat(query(adapter, dw, db.getPassword(), "SHOW COLUMNS FROM items").getRows())
                    .extracting(r -> String.valueOf(r.get(0))).containsExactly("id", "name");
        }
    }

    private static DataWarehouseQueryResult query(JdbcDataWarehouseSqlAdapter adapter, DataWarehouse dw, String password, String sql) {
        Tenant tenant = new Tenant();
        tenant.setId("tenant-1");
        Secret secret = new Secret();
        secret.setData(Base64.getEncoder().encodeToString(password.getBytes(StandardCharsets.UTF_8)));
        return adapter.query(tenant, dw, secret, ReadOnlySqlClassifier.classify(sql), 0, 100).block();
    }

    private static String privateAddress() throws SocketException {
        for (NetworkInterface nic : Collections.list(NetworkInterface.getNetworkInterfaces())) {
            if (!nic.isUp() || nic.isLoopback() || nic.isVirtual()) {
                continue;
            }
            for (java.net.InetAddress a : Collections.list(nic.getInetAddresses())) {
                if (a instanceof java.net.Inet4Address && a.isSiteLocalAddress()) {
                    return a.getHostAddress();
                }
            }
        }
        throw new IllegalStateException("no private IPv4 address on this workstation");
    }
}
