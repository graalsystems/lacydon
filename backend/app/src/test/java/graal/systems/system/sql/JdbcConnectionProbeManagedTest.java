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
 * ADR 0108, point A du retour de Vincent du 2026-11-04 : une connexion qui désigne l'entrepôt GÉRÉ du locataire se joint
 * par la politique de l'entrepôt géré ({@code <dw-sig40>.<ns>.svc}, ClusterIP privée admise) et en verify-full sur le
 * certificat de l'entrepôt — et la garde anti-SSRF reste entière pour tout le reste : le MÊME hôte sans la référence,
 * un hôte privé quelconque, un entrepôt dont l'hôte stocké vise un autre service ou un namespace interdit.
 */
class JdbcConnectionProbeManagedTest {

    static final String DW_ID = "4c699448-0000-4000-8000-000000000001";
    static final String SERVICE = JdbcDataWarehouseSqlAdapter.managedServiceName(DW_ID);
    static final String HOST = SERVICE + ".graal-c360.svc";
    static final String PEM = "-----BEGIN CERTIFICATE-----\nMIIBmanaged\n-----END CERTIFICATE-----\n";

    /** Le DNS du cluster : la ClusterIP du Service, une adresse PRIVÉE (refusée par la règle ordinaire). */
    private final ExternalJdbc.Resolver clusterDns = name -> new InetAddress[]{InetAddress.getByName("10.43.12.7")};
    private final List<String> urls = new ArrayList<>();
    private final List<Properties> properties = new ArrayList<>();

    private JdbcConnectionProbe probe() {
        JdbcConnectionProbe probe = new JdbcConnectionProbe();
        probe.setNetwork(this.clusterDns, (url, p) -> {
            this.urls.add(url);
            this.properties.add(p);
            throw new SQLException("joint (simulé)", "08001");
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
    @DisplayName("entrepôt GÉRÉ désigné : l'hôte du Service passe, en verify-full sur SON certificat, sans allowed-cidrs")
    void aManagedWarehouseIsJoinedAtItsServiceWithItsPinnedCertificate() {
        JdbcConnectionProbe probe = probe();
        ConnectionTestResult result = probe.test(connection(HOST), "secret", managed(HOST, PEM));

        assertThat(result.isOk()).as("joint puis refusé par le serveur simulé : le contrôle de destination est passé").isFalse();
        assertThat(this.urls).containsExactly("jdbc:postgresql://" + HOST + ":5432/analytics");
        Properties p = this.properties.get(0);
        assertThat(p.getProperty("sslmode")).isEqualTo("verify-full");
        assertThat(p.getProperty("sslrootcert")).as("le certificat de l'entrepôt, seul ancrage").isNotBlank();
        assertThat(p.getProperty("user")).isEqualTo("dbt");
    }

    @Test
    @DisplayName("l'hôte et le port viennent de l'ENTREPÔT, pas de la ligne de la connexion")
    void hostAndPortAreTheWarehouses() {
        JdbcConnectionProbe probe = probe();
        DataConnection edited = connection("metadata.google.internal");
        edited.setPort(80);
        probe.test(edited, "secret", managed(HOST, PEM));
        assertThat(this.urls).containsExactly("jdbc:postgresql://" + HOST + ":5432/analytics");
    }

    @Test
    @DisplayName("REFUS : le MÊME hôte sans référence à l'entrepôt (connexion ordinaire, autre locataire) reste refusé")
    void theSameHostWithoutTheReferenceIsRefused() {
        JdbcConnectionProbe probe = probe();
        DataConnection plain = connection(HOST);
        plain.setDataWarehouseId(null);
        assertRefused(() -> probe.test(plain, "secret"), "host is not allowed");
        assertRefused(() -> probe.test(plain, "secret", null), "graal.connections.allowed-cidrs");
        assertThat(this.urls).as("le mot de passe n'est jamais parti").isEmpty();
    }

    @Test
    @DisplayName("REFUS : un entrepôt externe sur une adresse privée, ou une connexion vers une IP privée, sans exception de l'exploitant")
    void aPrivateExternalHostIsRefused() {
        JdbcConnectionProbe probe = probe();
        DataConnection external = connection("10.1.2.3");
        external.setDataWarehouseId(null);
        assertRefused(() -> probe.test(external, "secret"), "host is not allowed");
        assertThat(this.urls).isEmpty();
    }

    @Test
    @DisplayName("REFUS : un entrepôt dont l'hôte stocké vise un AUTRE service, ou un namespace interdit, n'ouvre rien")
    void aTamperedWarehouseHostIsRefused() {
        JdbcConnectionProbe probe = probe();
        assertRefused(() -> probe.test(connection(HOST), "secret", managed("postgres.graal-c360.svc", PEM)), "host is not allowed");
        assertRefused(() -> probe.test(connection(HOST), "secret", managed(SERVICE + ".kube-system.svc", PEM)), "host is not allowed");
        assertRefused(() -> probe.test(connection(HOST), "secret", managed("10.43.12.7", PEM)), "host is not allowed");
        assertThat(this.urls).isEmpty();
    }

    @Test
    @DisplayName("REFUS : un entrepôt d'un autre moteur (mysql désigné par une connexion postgresql)")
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
    @DisplayName("base gérée d'avant TLS (pas de certificat) : la règle de chiffrement de la connexion, sans épingle")
    void aWarehouseWithoutCertificateUsesTheConnectionSslMode() {
        JdbcConnectionProbe probe = probe();
        DataConnection c = connection(HOST);
        c.setSslMode("require");
        probe.test(c, "secret", managed(HOST, null));
        assertThat(this.properties.get(0).getProperty("sslmode")).isEqualTo("require");
        assertThat(this.properties.get(0).getProperty("sslrootcert")).isNull();
    }
}
