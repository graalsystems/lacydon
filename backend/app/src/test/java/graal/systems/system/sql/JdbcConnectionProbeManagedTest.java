package graal.systems.system.sql;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import graal.systems.system.*;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR 0108, point A of Vincent's feedback of 2026-11-04: a connection that designates the tenant's MANAGED warehouse is
 * joined through the managed warehouse's policy ({@code <dw-sig40>.<ns>.svc}, private ClusterIP admitted) and in
 * verify-full on the warehouse's certificate — and the anti-SSRF guard stays whole for all the rest: the SAME host
 * without the reference, any private host, a warehouse whose stored host targets another service or a forbidden
 * namespace.
 */
class JdbcConnectionProbeManagedTest {

    static final String DW_ID = "4c699448-0000-4000-8000-000000000001";
    static final String SERVICE = JdbcDataWarehouseSqlAdapter.managedServiceName(DW_ID);
    static final String HOST = SERVICE + ".graal-c360.svc";
    static final String PEM = "-----BEGIN CERTIFICATE-----\nMIIBmanaged\n-----END CERTIFICATE-----\n";

    /** The cluster DNS: the Service's ClusterIP, a PRIVATE address (refused by the ordinary rule). */
    private final ExternalJdbc.Resolver clusterDns = name -> new InetAddress[]{InetAddress.getByName("10.43.12.7")};
    private final List<String> urls = new ArrayList<>();
    private final List<Properties> properties = new ArrayList<>();

    private JdbcConnectionProbe probe() {
        JdbcConnectionProbe probe = new JdbcConnectionProbe();
        probe.setNetwork(this.clusterDns, (url, p) -> {
            this.urls.add(url);
            this.properties.add(p);
            throw new SQLException("reached (simulated)", "08001");
        });
        return probe;
    }

    static DataWarehouse managed(String host, String pem) {
        PostgreSQLOptions o = new PostgreSQLOptions();
        o.setHost(host);
        o.setPort(5432);
        o.setDatabase("analytics");
        o.setTlsCertificate(pem);
        DataWarehouse dw = new DataWarehouse();
        dw.setId(DW_ID);
        dw.setType("managed");
        dw.setOptions(o);
        return dw;
    }

    static DataConnection connection(String host) {
        DataConnection c = new DataConnection();
        c.setId("c-1");
        c.setType(DataConnection.POSTGRESQL);
        c.setHost(host);
        c.setPort(5432);
        c.setDatabase("analytics");
        c.setUsername("dbt");
        c.setDataWarehouseId(DW_ID);
        return c;
    }

    private static void assertRefused(Runnable call, String reason) {
        assertThatThrownBy(call::run)
                .isInstanceOf(InternalException.class)
                .satisfies(e -> {
                    assertThat(((InternalException) e).getError().getCode()).isEqualTo("CONNECTION_INVALID");
                    assertThat(e.getMessage()).contains(reason);
                });
    }

    @Test
    @DisplayName("designated MANAGED warehouse: the Service host passes, in verify-full on ITS certificate, without allowed-cidrs")
    void aManagedWarehouseIsJoinedAtItsServiceWithItsPinnedCertificate() {
        JdbcConnectionProbe probe = probe();
        ConnectionTestResult result = probe.test(connection(HOST), "secret", managed(HOST, PEM));

        assertThat(result.isOk()).as("reached then refused by the simulated server: the destination check passed").isFalse();
        assertThat(this.urls).containsExactly("jdbc:postgresql://" + HOST + ":5432/analytics");
        Properties p = this.properties.get(0);
        assertThat(p.getProperty("sslmode")).isEqualTo("verify-full");
        assertThat(p.getProperty("sslrootcert")).as("the warehouse certificate, the only anchor").isNotBlank();
        assertThat(p.getProperty("user")).isEqualTo("dbt");
    }

    @Test
    @DisplayName("host and port come from the WAREHOUSE, not from the connection row")
    void hostAndPortAreTheWarehouses() {
        JdbcConnectionProbe probe = probe();
        DataConnection edited = connection("metadata.google.internal");
        edited.setPort(80);
        probe.test(edited, "secret", managed(HOST, PEM));
        assertThat(this.urls).containsExactly("jdbc:postgresql://" + HOST + ":5432/analytics");
    }

    @Test
    @DisplayName("REFUSAL: the SAME host without a reference to the warehouse (ordinary connection, another tenant) stays refused")
    void theSameHostWithoutTheReferenceIsRefused() {
        JdbcConnectionProbe probe = probe();
        DataConnection plain = connection(HOST);
        plain.setDataWarehouseId(null);
        assertRefused(() -> probe.test(plain, "secret"), "host is not allowed");
        assertRefused(() -> probe.test(plain, "secret", null), "graal.connections.allowed-cidrs");
        assertThat(this.urls).as("the password was never sent").isEmpty();
    }

    @Test
    @DisplayName("REFUSAL: an external warehouse on a private address, or a connection to a private IP, without an operator exception")
    void aPrivateExternalHostIsRefused() {
        JdbcConnectionProbe probe = probe();
        DataConnection external = connection("10.1.2.3");
        external.setDataWarehouseId(null);
        assertRefused(() -> probe.test(external, "secret"), "host is not allowed");
        assertThat(this.urls).isEmpty();
    }

    @Test
    @DisplayName("REFUSAL: a warehouse whose stored host targets ANOTHER service, or a forbidden namespace, opens nothing")
    void aTamperedWarehouseHostIsRefused() {
        JdbcConnectionProbe probe = probe();
        assertRefused(() -> probe.test(connection(HOST), "secret", managed("postgres.graal-c360.svc", PEM)), "host is not allowed");
        assertRefused(() -> probe.test(connection(HOST), "secret", managed(SERVICE + ".kube-system.svc", PEM)), "host is not allowed");
        assertRefused(() -> probe.test(connection(HOST), "secret", managed("10.43.12.7", PEM)), "host is not allowed");
        assertThat(this.urls).isEmpty();
    }

    @Test
    @DisplayName("REFUSAL: a warehouse of another engine (mysql designated by a postgresql connection)")
    void anotherEngineIsRefused() {
        JdbcConnectionProbe probe = probe();
        DataWarehouse mysql = managed(HOST, PEM);
        MySQLOptions o = new MySQLOptions();
        o.setHost(HOST);
        o.setPort(3306);
        mysql.setOptions(o);
        assertRefused(() -> probe.test(connection(HOST), "secret", mysql), "another engine");
    }

    @Test
    @DisplayName("managed database from before TLS (no certificate): the connection's encryption rule, without pin")
    void aWarehouseWithoutCertificateUsesTheConnectionSslMode() {
        JdbcConnectionProbe probe = probe();
        DataConnection c = connection(HOST);
        c.setSslMode("require");
        probe.test(c, "secret", managed(HOST, null));
        assertThat(this.properties.get(0).getProperty("sslmode")).isEqualTo("require");
        assertThat(this.properties.get(0).getProperty("sslrootcert")).isNull();
    }
}
