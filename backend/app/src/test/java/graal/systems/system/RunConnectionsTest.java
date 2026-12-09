package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.FeatureDisabledException;
import graal.systems.core.InternalException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Lot L1 (ADR 0083 §2, 2026-10-21) : ce qu'une connexion citée par un job demande à la NetworkPolicy du run. */
class RunConnectionsTest {

    private static DataConnection db(String id, String host, int port) {
        DataConnection c = new DataConnection();
        c.setId(id);
        c.setType(DataConnection.POSTGRESQL);
        c.setHost(host);
        c.setPort(port);
        return c;
    }

    private static DataConnection http(String id, String baseUrl) {
        DataConnection c = new DataConnection();
        c.setId(id);
        c.setType(DataConnection.HTTP);
        c.setBaseUrl(baseUrl);
        return c;
    }

    private static void assertCode(Throwable e, String code) {
        assertThat(e).isInstanceOfSatisfying(InternalException.class, i -> assertThat(i.getError().getCode()).isEqualTo(code));
    }

    @Test
    @DisplayName("un id qui n'est pas une connexion du projet : 400 RUN_CONNECTION_INVALID, nommé")
    void unknownConnectionIsRefused() {
        assertThatThrownBy(() -> RunConnections.select(List.of("autre"), List.of(db("pg", "h", 5432)), "p1"))
                .satisfies(e -> assertCode(e, "RUN_CONNECTION_INVALID")).hasMessageContaining("autre");
    }

    @Test
    @DisplayName("ADR 0114, K2 (PR 3) : une identité désignée NON projetée (introuvable, autre projet, source K3) — 400 RUN_CONNECTION_INVALID nommé ; projetée — servie")
    void aConnectionThatDesignatesAKerberosIdentityIsServedOnlyProjected() {
        DataConnection hdfs = new DataConnection();
        hdfs.setId("lac");
        hdfs.setType(DataConnection.HDFS);
        hdfs.setHost("nn.acme.test");
        hdfs.setKerberosIdentityId("i-1");
        assertThatThrownBy(() -> RunConnections.select(List.of("lac"), List.of(hdfs), "p1"))
                .satisfies(e -> assertCode(e, "RUN_CONNECTION_INVALID")).hasMessageContaining("lac").hasMessageContaining("kerberos_identity_id");
        project(hdfs, "i-1");
        assertThat(RunConnections.select(List.of("lac"), List.of(hdfs), "p1")).containsExactly(hdfs);
    }

    private static DataConnection project(DataConnection c, String identityId) {
        KerberosIdentity identity = new KerberosIdentity();
        identity.setId(identityId);
        identity.setSource(KerberosIdentity.KEYTAB);
        identity.setPrincipal("svc@AD.ACME.FR");
        KerberosRealm realm = new KerberosRealm();
        realm.setName("AD.ACME.FR");
        realm.setKdcs(List.of("dc1.ad.acme.fr", "10.20.0.5:88"));
        c.setKerberosIdentityId(identityId);
        c.setKerberosPrincipal("svc@AD.ACME.FR");
        c.setKerberosKdcs(realm.getKdcs());
        c.setKerberosProjection(new KerberosProjection(identity, realm, List.of()));
        return c;
    }

    @Test
    @DisplayName("ADR 0114, K2 (PR 3) : une identité par run — deux identités → 400 ; mélange explicite / implicite → 400 « convert » ; à l'écriture du job comme au lancement")
    void oneKerberosIdentityPerRun() {
        DataConnection a = project(hdfs("a"), "i-1");
        DataConnection b = project(hdfs("b"), "i-2");
        DataConnection same = project(hdfs("same"), "i-1");
        DataConnection legacy = hdfs("legacy");
        legacy.setKerberosPrincipal("svc@AD.ACME.FR");
        legacy.setKerberosKdcs(List.of("dc1.ad.acme.fr"));
        DataConnection managed = hdfs("managed");
        managed.setKerberosManaged(true);
        DataConnection plain = hdfs("plain");
        assertThatThrownBy(() -> RunConnections.select(List.of("a", "b"), List.of(a, b), "p1"))
                .satisfies(e -> assertCode(e, "RUN_CONNECTION_INVALID")).hasMessageContaining("2 Kerberos identities");
        for (DataConnection implicit : List.of(legacy, managed)) {
            assertThatThrownBy(() -> RunConnections.select(List.of("a", implicit.getId()), List.of(a, implicit), "p1"))
                    .satisfies(e -> assertCode(e, "RUN_CONNECTION_INVALID")).hasMessageContaining("convert [" + implicit.getId() + "]");
        }
        assertThat(RunConnections.select(List.of("a", "same", "plain"), List.of(a, same, plain), "p1")).containsExactly(a, same, plain);
        assertThat(RunConnections.select(List.of("legacy", "managed"), List.of(legacy, managed), "p1")).as("implicites : refus au lancement, inchangé")
                .hasSize(2);
    }

    @Test
    @DisplayName("ADR 0114, K2 (PR 3) : les KDC du realm DÉCLARÉ d'une identité vont à realmKdcs (politique de destination), pas aux hôtes ordinaires")
    void declaredRealmKdcsAreApart() {
        RunConnections.Destinations d = RunConnections.of(List.of(project(hdfs("a"), "i-1")));
        assertThat(d.realmKdcs()).containsExactly("dc1.ad.acme.fr:88", "10.20.0.5:88");
        assertThat(d.hostPorts()).containsExactly("nn.acme.test:9870", "nn.acme.test:8020");
        assertThat(d.isEmpty()).isFalse();
    }

    private static DataConnection hdfs(String id) {
        DataConnection c = new DataConnection();
        c.setId(id);
        c.setType(DataConnection.HDFS);
        c.setHost("nn.acme.test");
        c.setPort(9870);
        return c;
    }

    @Test
    @DisplayName("plus de 16 connexions : refusé")
    void tooManyConnectionsAreRefused() {
        List<String> ids = java.util.stream.IntStream.range(0, RunConnections.MAX + 1).mapToObj(i -> "c" + i).toList();
        assertThatThrownBy(() -> RunConnections.select(ids, List.of(), "p1")).satisfies(e -> assertCode(e, "RUN_CONNECTION_INVALID"));
    }

    @Test
    @DisplayName("hôte <svc>.<ns>.svc : une règle namespace + port, jamais un /32 ; hôte externe : reste hôte:port")
    void clusterHostBecomesANamespaceRule() {
        RunConnections.Destinations d = RunConnections.of(List.of(
                db("pg", "insights-pg.client360.svc.cluster.local", 5432),
                db("ext", "10.0.0.5", 5432),
                db("court", "pg.autre.svc", 6432)));
        assertThat(d.clusterPorts()).containsExactlyInAnyOrder("client360:5432", "autre:6432");
        assertThat(d.hostPorts()).containsExactly("10.0.0.5:5432");
        assertThat(d.fqdns()).isEmpty();
        assertThat(RunConnections.namespaceRules(d.clusterPorts(), List.of("graal-run"))).extracting(r -> r.get("namespace") + "=" + r.get("ports"))
                .containsExactly("autre=[6432]", "client360=[5432]");
    }

    @Test
    @DisplayName("entrepôt géré dw-<sig>.graal-c360.svc:5432 : le run ouvre graal-c360:5432 (et rien d'autre)")
    void managedWarehouseHostOpensItsNamespacePort() {
        RunConnections.Destinations d = RunConnections.of(List.of(db("dw", "dw-0123456789abcdef.graal-c360.svc", 5432)));
        assertThat(d.clusterPorts()).containsExactly("graal-c360:5432");
        assertThat(d.hostPorts()).isEmpty();
        assertThat(RunConnections.namespaceRules(d.clusterPorts(), List.of("graal-run", "graal", "ingress-nginx")))
                .extracting(r -> r.get("namespace") + "=" + r.get("ports")).containsExactly("graal-c360=[5432]");
    }

    @Test
    @DisplayName("hdfs kerbérisé (ADR 0105, H1) : namenode (WebHDFS, RPC), datanodes déclarés (9864, 9866) et KDC (88 par défaut)")
    void kerberizedHdfsOpensDatanodesAndKdcs() {
        DataConnection hdfs = new DataConnection();
        hdfs.setId("datalake");
        hdfs.setType(DataConnection.HDFS);
        hdfs.setHost("nn.example.com");
        hdfs.setDatanodes(List.of("dn1.example.com", "dn2.example.com"));
        hdfs.setKerberosPrincipal("graal-svc@EXAMPLE.COM");
        hdfs.setKerberosKdcs(List.of("kdc1.example.com", "kdc2.example.com:750"));
        assertThat(RunConnections.of(List.of(hdfs)).hostPorts()).containsExactlyInAnyOrder(
                "nn.example.com:9870", "nn.example.com:8020",
                "dn1.example.com:9864", "dn1.example.com:9866", "dn2.example.com:9864", "dn2.example.com:9866",
                "kdc1.example.com:88", "kdc2.example.com:750");
        hdfs.setKerberosPrincipal(null);
        assertThat(RunConnections.of(List.of(hdfs)).hostPorts()).doesNotContain("kdc1.example.com:88");
    }

    @Test
    @DisplayName("un run n'ouvre pas kube-*, la plateforme, l'ingress ni graal-run par une connexion")
    void systemNamespacesAreRefused() {
        for (String namespace : List.of("kube-system", "graal", "graal-run")) {
            assertThatThrownBy(() -> RunConnections.namespaceRules(Set.of(namespace + ":5432"), List.of("graal", "graal-run")))
                    .as(namespace).satisfies(e -> assertCode(e, "RUN_CONNECTION_INVALID"));
        }
    }

    @Test
    @DisplayName("connexion http : son FQDN exact (443) ; ni IP, ni joker, ni http clair, ni autre port")
    void httpConnectionBecomesAnExactFqdn() {
        assertThat(RunConnections.of(List.of(http("api", "https://API.Exemple.fr/v1"))).fqdns()).containsExactly("api.exemple.fr");
        assertThat(RunConnections.of(List.of(http("api", "https://api.exemple.fr:443"))).fqdns()).containsExactly("api.exemple.fr");
        for (String url : List.of("https://10.1.2.3/v1", "http://api.exemple.fr", "https://api.exemple.fr:8443", "https://*.exemple.fr", "https://localhost")) {
            assertThatThrownBy(() -> RunConnections.of(List.of(http("api", url)))).as(url).satisfies(e -> assertCode(e, "RUN_CONNECTION_INVALID"));
        }
    }

    @Test
    @DisplayName("ADR 0112 : le point de jeton d'un mode OAuth s'ouvre comme base_url — FQDN exact en 443, ou règle de service")
    void oauthTokenEndpointIsOpened() {
        DataConnection graph = http("graph", "https://graph.microsoft.com");
        graph.setAuthType(DataConnection.OAUTH2_CLIENT_CREDENTIALS);
        graph.setTokenUrl("https://login.microsoftonline.com/t-1/oauth2/v2.0/token");
        assertThat(RunConnections.of(List.of(graph)).fqdns()).containsExactly("login.microsoftonline.com", "graph.microsoft.com");
        assertThatThrownBy(() -> RunConnections.requireFqdnSupport(List.of(graph), false)).isInstanceOf(FeatureDisabledException.class);

        DataConnection inCluster = http("mock", "http://graph-mock.client360.svc:8000");
        inCluster.setAuthType(DataConnection.OAUTH2_JWT_BEARER);
        inCluster.setTokenUrl("https://oauth-mock.client360.svc:8443/token");
        RunConnections.Destinations d = RunConnections.of(List.of(inCluster));
        assertThat(d.fqdns()).isEmpty();
        assertThat(d.clusterPorts()).contains("client360:8443", "client360:8000");
        RunConnections.requireFqdnSupport(List.of(inCluster), false);

        for (String url : List.of("https://10.1.2.3/token", "https://login.microsoftonline.com:8443/t")) {
            DataConnection bad = http("bad", "https://graph.microsoft.com");
            bad.setAuthType(DataConnection.OAUTH2_CLIENT_CREDENTIALS);
            bad.setTokenUrl(url);
            assertThatThrownBy(() -> RunConnections.of(List.of(bad))).as(url).satisfies(e -> assertCode(e, "RUN_CONNECTION_INVALID"));
        }
        // Sans mode OAuth, token_url (qu'une connexion validée n'a pas) n'ouvre rien.
        DataConnection bearer = http("b", "https://graph.microsoft.com");
        bearer.setAuthType("bearer");
        bearer.setTokenUrl("https://login.microsoftonline.com/t");
        assertThat(RunConnections.of(List.of(bearer)).fqdns()).containsExactly("graph.microsoft.com");
    }

    @Test
    @DisplayName("sans Cilium, une connexion http : 501 feature_disabled run-egress/fqdn ; une base : rien")
    void httpWithoutCiliumIs501() {
        List<DataConnection> withHttp = List.of(db("pg", "h", 5432), http("api", "https://api.exemple.fr"));
        assertThatThrownBy(() -> RunConnections.requireFqdnSupport(withHttp, false))
                .isInstanceOfSatisfying(FeatureDisabledException.class, e -> assertThat(e.getMessage()).contains(RunConnections.FQDN_FEATURE));
        RunConnections.requireFqdnSupport(withHttp, true);
        RunConnections.requireFqdnSupport(List.of(db("pg", "h", 5432)), false);
    }

    @Test
    @DisplayName("connexion http vers un service du cluster : règle de namespace et port, sans Cilium ni FQDN")
    void httpToAClusterServiceIsANamespaceRule() {
        List<DataConnection> mocks = List.of(http("boond", "http://boondmanager-mock.client360.svc:8000"),
                http("graph", "https://entra-mock.client360.svc.cluster.local"));
        RunConnections.requireFqdnSupport(mocks, false);
        RunConnections.Destinations d = RunConnections.of(mocks);
        assertThat(d.fqdns()).isEmpty();
        assertThat(d.hostPorts()).isEmpty();
        assertThat(d.clusterPorts()).containsExactlyInAnyOrder("client360:8000", "client360:443");
        assertThatThrownBy(() -> RunConnections.namespaceRules(RunConnections.of(List.of(http("k", "http://api.kube-system.svc"))).clusterPorts(), List.of()))
                .satisfies(e -> assertCode(e, "RUN_CONNECTION_INVALID"));
    }
    @Test
    @DisplayName("connexion http épinglée (2026-10-27) : ni FQDN ni Cilium, une entrée nom → adresse sur le port de base_url")
    void pinnedHttpNeedsNoFqdnNorCilium() {
        DataConnection om = http("om", "https://catalog.shared.operateur.com");
        om.setAddress("10.0.240.3");
        RunConnections.Destinations d = RunConnections.of(List.of(om, http("api", "https://api.exemple.fr")));
        assertThat(d.pinned()).containsExactly(new RunConnections.Pinned("catalog.shared.operateur.com", "10.0.240.3", 443));
        assertThat(d.fqdns()).containsExactly("api.exemple.fr");
        assertThat(d.hostPorts()).isEmpty();
        RunConnections.requireFqdnSupport(List.of(om), false);
        assertThatThrownBy(() -> RunConnections.requireFqdnSupport(List.of(om, http("api", "https://api.exemple.fr")), false))
                .isInstanceOf(FeatureDisabledException.class);
        DataConnection port = http("p", "http://catalog.shared.operateur.com:8585");
        port.setAddress("10.0.240.3");
        assertThat(RunConnections.of(List.of(port)).pinned()).extracting(RunConnections.Pinned::port).containsExactly(8585);
    }
}
