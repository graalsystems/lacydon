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
import graal.systems.core.extension.DatabaseKind.Use;
import graal.systems.core.net.DestinationPolicy;
import graal.systems.system.ConnectionTestResult;
import graal.systems.system.DataConnection;
import graal.systems.system.DataWarehouse;
import graal.systems.system.DatabaseKinds;
import graal.systems.system.ModuleOptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/** ADR 0140: what reaches the driver of a declared kind, and what is answered when the kind cannot be used. */
class DeclaredDatabaseKindTest {

    private static final DatabaseKinds KINDS = new DatabaseKinds(List.of(SampleDatabaseKind.mariadb()));

    private final List<String> urls = new ArrayList<>();
    private final List<Properties> properties = new ArrayList<>();

    private static DataConnection connection(String host) {
        DataConnection c = new DataConnection();
        c.setId("cnx-1");
        c.setType(DataConnection.MODULE);
        c.setKind(SampleDatabaseKind.ID);
        c.setHost(host);
        c.setPort(3307);
        c.setDatabase("sales");
        c.setUsername("reader");
        return c;
    }

    /** A probe whose driver records what it receives, and whose names resolve to one public address. */
    private JdbcConnectionProbe probe(DatabaseKinds kinds, String address) {
        JdbcConnectionProbe probe = new JdbcConnectionProbe();
        probe.setDatabaseKinds(kinds);
        probe.setNetwork(host -> new InetAddress[]{InetAddress.getByName(address)}, (url, p) -> {
            this.urls.add(url);
            this.properties.add(p);
            throw new SQLException("recorded");
        });
        return probe;
    }

    @Test
    @DisplayName("the driver receives the address of the kind, the user, the password, and what keeps it on the checked host")
    void whatTheDriverReceives() {
        assertThat(probe(KINDS, "8.8.8.8").test(connection("db.example.com"), "xxxxxxxx").isOk()).isFalse();
        assertThat(this.urls).containsExactly(
                "jdbc:mariadb://db.example.com:3307/sales?allowLocalInfile=false&allowMultiQueries=false&connectTimeout=10000&sslMode=verify-full");
        assertThat(this.properties.get(0).stringPropertyNames()).containsExactlyInAnyOrder("user", "password", "permitRedirect");
        assertThat(this.properties.get(0).getProperty("permitRedirect")).isEqualTo("false");
    }

    @Test
    @DisplayName("a kind with a driver the platform uses gets the same protection against a server that sends it elsewhere")
    void staysOnTheCheckedHost() {
        assertThat(given("com.microsoft.sqlserver.jdbc.SQLServerDriver", "jdbc:sqlserver://{host}:{port};encrypt=true"))
                .containsEntry("socketFactoryClass", GuardedSocketFactory.class.getName());
        assertThat(given("com.ibm.db2.jcc.DB2Driver", "jdbc:db2://{host}:{port}/d"))
                .containsEntry("maxRetriesForClientReroute", "0").containsEntry("enableSeamlessFailover", "2")
                .containsEntry("enableClientAffinitiesList", "2").containsEntry("enableSysplexWLB", "false");
        assertThat(given("com.example.OtherDriver", "jdbc:other://{host}:{port}/d")).containsOnlyKeys("user", "password");
        assertThat(this.urls).hasSize(3);
    }

    @Test
    @DisplayName("the driver a kind names opens its connections, never another one that takes the same address")
    void theDriverOfTheKind() throws Exception {
        String host = FakeOracleListener.address().getHostAddress();
        try (FakeOracleListener server = FakeOracleListener.count(FakeOracleListener.address())) {
            for (String driver : new String[]{"org.postgresql.Driver", "org.mariadb.jdbc.Driver"}) {
                ModuleOptions options = options(driver, "jdbc:mariadb://{host}:{port}/?allowLocalInfile=false");
                options.setHost(host);
                options.setPort(server.port());
                assertThatThrownBy(() -> ExternalJdbc.connect("dw-1", options, "u", "p", InetAddress::getAllByName,
                        ExternalJdbc.DRIVER_MANAGER, DestinationPolicy.of(host + "/32"))).hasMessageContaining("connection failed");
                assertThat(server.clients()).as(driver).isEqualTo(driver.startsWith("org.mariadb") ? 1 : 0);
            }
        }
    }

    private Properties given(String driver, String address) {
        ExternalJdbc.connect("dw-1", options(driver, address), "u", "p", name -> new InetAddress[]{InetAddress.getByName("8.8.8.8")}, (url, p) -> {
            this.urls.add(url);
            this.properties.add(p);
            return null;
        }, DestinationPolicy.STRICT);
        return this.properties.getLast();
    }

    private static ModuleOptions options(String driver, String address) {
        ModuleOptions options = new ModuleOptions();
        options.setKind(SampleDatabaseKind.ID);
        options.setHost("db.example.com");
        options.setPort(3307);
        return options.resolve(new DatabaseKinds(List.of(SampleDatabaseKind.mariadb().withDriver(driver)
                .withAddress(graal.systems.core.extension.DatabaseKind.DatabaseName.NONE, address))));
    }

    @Test
    @DisplayName("the destination rule of the platform applies: a private address is refused before the driver")
    void destination() {
        for (String address : new String[]{"127.0.0.1", "10.0.0.5", "169.254.169.254"}) {
            ConnectionTestResult result = null;
            try {
                result = probe(KINDS, address).test(connection("db.example.com"), "xxxxxxxx");
            } catch (InternalException e) {
                assertThat(e.getError().getCode()).isEqualTo("CONNECTION_INVALID");
            }
            assertThat(result == null || !result.isOk()).as(address).isTrue();
        }
        assertThat(this.urls).as("the driver was never called").isEmpty();
    }

    @Test
    @DisplayName("loopback written in other forms is refused with the real name resolution, before the driver")
    void disguisedLoopback() {
        for (String host : new String[]{"[::1]", "::1", "::ffff:127.0.0.1", "2130706433", "127.1", "0x7f000001", "localhost"}) {
            JdbcConnectionProbe probe = probe(KINDS, "8.8.8.8");
            probe.setNetwork(InetAddress::getAllByName, (url, p) -> {
                this.urls.add(url);
                throw new SQLException("recorded");
            });
            ConnectionTestResult result = null;
            try {
                result = probe.test(connection(host), "xxxxxxxx");
            } catch (InternalException e) {
                assertThat(e.getError().getCode()).as(host).isEqualTo("CONNECTION_INVALID");
            }
            assertThat(result == null || !result.isOk()).as(host).isTrue();
        }
        assertThat(this.urls).as("the driver was never called").isEmpty();
    }

    @Test
    @DisplayName("no module declares the kind, the driver is missing, or the use is not offered: said, and no driver call")
    void unusable() {
        DataConnection c = connection("db.example.com");
        ConnectionTestResult orphan = probe(DatabaseKinds.NONE, "8.8.8.8").test(c, "xxxxxxxx");
        assertThat(orphan.isOk()).isFalse();
        assertThat(orphan.getMessage()).isEqualTo(DatabaseKinds.unknown(SampleDatabaseKind.ID));
        assertThatThrownBy(() -> probe(DatabaseKinds.NONE, "8.8.8.8").inspect(c, "xxxxxxxx", null, 10))
                .isInstanceOf(InternalException.class).hasMessageContaining("CONNECTION_INVALID");

        DatabaseKinds missing = new DatabaseKinds(List.of(SampleDatabaseKind.mariadb().withDriver("com.example.MissingDriver")));
        assertThat(probe(missing, "8.8.8.8").test(c, "xxxxxxxx").getMessage())
                .contains("is not installed", "drivers directory");
        assertThat(probe(missing, "8.8.8.8").hasDriver("com.example.MissingDriver")).isFalse();

        DatabaseKinds jobsOnly = new DatabaseKinds(List.of(SampleDatabaseKind.mariadb().withUses(EnumSet.of(Use.JOBS))));
        assertThat(probe(jobsOnly, "8.8.8.8").test(c, "xxxxxxxx").getMessage()).contains("not offered");
        assertThatThrownBy(() -> probe(jobsOnly, "8.8.8.8").inspect(c, "xxxxxxxx", null, 10))
                .isInstanceOf(InternalException.class).hasMessageContaining("CONNECTION_INVALID");
        assertThat(this.urls).isEmpty();
    }

    @Test
    @DisplayName("a warehouse of a kind that cannot serve says which piece is missing")
    void warehouse() {
        ModuleOptions options = new ModuleOptions();
        options.setKind(SampleDatabaseKind.ID);
        DataWarehouse dw = new DataWarehouse();
        dw.setId("dw-1");
        dw.setType("external");
        dw.setOptions(options);
        JdbcDataWarehouseSqlAdapter adapter = new JdbcDataWarehouseSqlAdapter("", "", "", "iceberg", "", "graal-api", "trino", 30);
        assertThat(adapter.missingFeature(dw)).isEqualTo("datawarehouse.kind." + SampleDatabaseKind.ID);
        adapter.setDatabaseKinds(KINDS);
        assertThat(adapter.missingFeature(dw)).isNull();
        adapter.setDatabaseKinds(new DatabaseKinds(List.of(SampleDatabaseKind.mariadb().withUses(EnumSet.of(Use.TEST)))));
        assertThat(adapter.missingFeature(dw)).isEqualTo("datawarehouse.kind." + SampleDatabaseKind.ID);
        adapter.setDatabaseKinds(new DatabaseKinds(List.of(SampleDatabaseKind.mariadb().withDriver("com.example.MissingDriver"))));
        assertThat(adapter.missingFeature(dw)).isEqualTo("datawarehouse.driver." + SampleDatabaseKind.ID);
    }

    @Test
    @DisplayName("a driver that does not answer is given up, and a connection it opens too late is closed")
    void bounded() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch opened = new CountDownLatch(1);
        Connection late = mock(Connection.class);
        ExternalJdbc.Connector slow = (url, p) -> {
            try {
                release.await();
            } catch (InterruptedException e) {
                // A driver that ignores the interruption.
                Thread.currentThread().interrupt();
                while (release.getCount() > 0) {
                    Thread.onSpinWait();
                }
            }
            opened.countDown();
            return late;
        };
        // Preemptive: without the limit, the call would not return and this test would never end.
        assertTimeoutPreemptively(Duration.ofSeconds(20), () ->
                assertThatThrownBy(() -> ExternalJdbc.bounded(slow, "jdbc:x://h", new Properties(), Duration.ofMillis(100)))
                        .isInstanceOf(SQLTimeoutException.class));
        release.countDown();
        assertThat(opened.await(60, TimeUnit.SECONDS)).isTrue();
        verify(late, org.mockito.Mockito.timeout(60_000)).close();
    }

    @Test
    @DisplayName("a driver that never returns holds a bounded number of attempts per address")
    void attemptsAreBounded() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        ExternalJdbc.Connector stuck = (url, p) -> {
            calls.incrementAndGet();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            throw new SQLException("released");
        };
        Duration limit = Duration.ofMillis(10);
        try {
            assertTimeoutPreemptively(Duration.ofSeconds(20), () -> {
                for (int i = 0; i < ExternalJdbc.MODULE_CONNECT_ATTEMPTS; i++) {
                    assertThatThrownBy(() -> ExternalJdbc.bounded(stuck, "jdbc:x://stuck", new Properties(), limit))
                            .hasMessageContaining("no connection after");
                }
                assertThatThrownBy(() -> ExternalJdbc.bounded(stuck, "jdbc:x://stuck", new Properties(), limit))
                        .hasMessageContaining("still waiting");
                // Another address is not held back.
                assertThatThrownBy(() -> ExternalJdbc.bounded(stuck, "jdbc:x://other", new Properties(), limit))
                        .hasMessageContaining("no connection after");
            });
        } finally {
            release.countDown();
        }
        assertThat(calls.get()).as("the refused attempt did not reach the driver")
                .isLessThanOrEqualTo(ExternalJdbc.MODULE_CONNECT_ATTEMPTS + 1);
        // Once the driver has returned, the address is free again.
        assertTimeoutPreemptively(Duration.ofSeconds(20), () -> {
            while (true) {
                try {
                    ExternalJdbc.bounded((url, p) -> null, "jdbc:x://stuck", new Properties(), Duration.ofSeconds(10));
                    return;
                } catch (SQLTimeoutException e) {
                    Thread.sleep(10);
                }
            }
        });
    }
}
