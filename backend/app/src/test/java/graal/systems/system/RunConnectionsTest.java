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

/** Lot L1 (ADR 0083 §2, 2026-10-21): what a connection cited by a job asks of the run's NetworkPolicy. */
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
    @DisplayName("an id that is not a connection of the project: explicit 400 RUN_CONNECTION_INVALID")
    void unknownConnectionIsRefused() {
        assertThatThrownBy(() -> RunConnections.select(List.of("other"), List.of(db("pg", "h", 5432)), "p1"))
                .satisfies(e -> assertCode(e, "RUN_CONNECTION_INVALID")).hasMessageContaining("other");
    }

    @Test
    @DisplayName("ADR 0114, K2 (PR 3): a designated identity NOT projected (not found, other project, source K3) — explicit 400 RUN_CONNECTION_INVALID; projected — served")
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
    @DisplayName("ADR 0114, K2 (PR 3): one identity per run — two identities → 400; explicit / implicit mix → 400 “convert”; on job write as on launch")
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
        assertThat(RunConnections.select(List.of("legacy", "managed"), List.of(legacy, managed), "p1")).as("implicit ones: refusal at launch, unchanged")
                .hasSize(2);
    }

    @Test
    @DisplayName("ADR 0114, K2 (PR 3): the KDCs of the DECLARED realm of an identity go to realmKdcs (destination policy), not to the ordinary hosts")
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
    @DisplayName("more than 16 connections: refused")
    void tooManyConnectionsAreRefused() {
        List<String> ids = java.util.stream.IntStream.range(0, RunConnections.MAX + 1).mapToObj(i -> "c" + i).toList();
        assertThatThrownBy(() -> RunConnections.select(ids, List.of(), "p1")).satisfies(e -> assertCode(e, "RUN_CONNECTION_INVALID"));
    }

    @Test
    @DisplayName("host <svc>.<ns>.svc: a namespace + port rule, never a /32; external host: stays host:port")
    void clusterHostBecomesANamespaceRule() {
        RunConnections.Destinations d = RunConnections.of(List.of(
                db("pg", "insights-pg.client360.svc.cluster.local", 5432),
                db("ext", "10.0.0.5", 5432),
                db("court", "pg.other.svc", 6432)));
        assertThat(d.clusterPorts()).containsExactlyInAnyOrder("client360:5432", "other:6432");
        assertThat(d.hostPorts()).containsExactly("10.0.0.5:5432");
        assertThat(d.fqdns()).isEmpty();
        assertThat(RunConnections.namespaceRules(d.clusterPorts(), List.of("graal-run"))).extracting(r -> r.get("namespace") + "=" + r.get("ports"))
                .containsExactly("client360=[5432]", "other=[6432]");
    }

    @Test
    @DisplayName("managed warehouse dw-<sig>.graal-c360.svc:5432: the run opens graal-c360:5432 (and nothing else)")
    void managedWarehouseHostOpensItsNamespacePort() {
        RunConnections.Destinations d = RunConnections.of(List.of(db("dw", "dw-0123456789abcdef.graal-c360.svc", 5432)));
        assertThat(d.clusterPorts()).containsExactly("graal-c360:5432");
        assertThat(d.hostPorts()).isEmpty();
        assertThat(RunConnections.namespaceRules(d.clusterPorts(), List.of("graal-run", "graal", "ingress-nginx")))
                .extracting(r -> r.get("namespace") + "=" + r.get("ports")).containsExactly("graal-c360=[5432]");
    }

    @Test
    @DisplayName("kerberized hdfs (ADR 0105, H1): namenode (WebHDFS, RPC), declared datanodes (9864, 9866) and KDC (88 by default)")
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
    @DisplayName("a run does not open kube-*, the platform, the ingress or graal-run through a connection")
    void systemNamespacesAreRefused() {
        for (String namespace : List.of("kube-system", "graal", "graal-run")) {
            assertThatThrownBy(() -> RunConnections.namespaceRules(Set.of(namespace + ":5432"), List.of("graal", "graal-run")))
                    .as(namespace).satisfies(e -> assertCode(e, "RUN_CONNECTION_INVALID"));
        }
    }

    @Test
    @DisplayName("http connection: its exact FQDN (443); no IP, no wildcard, no plain http, no other port")
    void httpConnectionBecomesAnExactFqdn() {
        assertThat(RunConnections.of(List.of(http("api", "https://API.Example.fr/v1"))).fqdns()).containsExactly("api.example.fr");
        assertThat(RunConnections.of(List.of(http("api", "https://api.example.fr:443"))).fqdns()).containsExactly("api.example.fr");
        for (String url : List.of("https://10.1.2.3/v1", "http://api.example.fr", "https://api.example.fr:8443", "https://*.example.fr", "https://localhost")) {
            assertThatThrownBy(() -> RunConnections.of(List.of(http("api", url)))).as(url).satisfies(e -> assertCode(e, "RUN_CONNECTION_INVALID"));
        }
    }

    @Test
    @DisplayName("ADR 0112: the token endpoint of an OAuth mode opens like base_url — exact FQDN on 443, or a service rule")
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
        // Without OAuth mode, token_url (which a validated connection does not have) opens nothing.
        DataConnection bearer = http("b", "https://graph.microsoft.com");
        bearer.setAuthType("bearer");
        bearer.setTokenUrl("https://login.microsoftonline.com/t");
        assertThat(RunConnections.of(List.of(bearer)).fqdns()).containsExactly("graph.microsoft.com");
    }

    @Test
    @DisplayName("without Cilium, an http connection: 501 feature_disabled run-egress/fqdn; a database: nothing")
    void httpWithoutCiliumIs501() {
        List<DataConnection> withHttp = List.of(db("pg", "h", 5432), http("api", "https://api.example.fr"));
        assertThatThrownBy(() -> RunConnections.requireFqdnSupport(withHttp, false))
                .isInstanceOfSatisfying(FeatureDisabledException.class, e -> assertThat(e.getMessage()).contains(RunConnections.FQDN_FEATURE));
        RunConnections.requireFqdnSupport(withHttp, true);
        RunConnections.requireFqdnSupport(List.of(db("pg", "h", 5432)), false);
    }

    @Test
    @DisplayName("http connection to a cluster service: namespace and port rule, without Cilium or FQDN")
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
    @DisplayName("pinned http connection (2026-10-27): neither FQDN nor Cilium, a name → address entry on the port of base_url")
    void pinnedHttpNeedsNoFqdnNorCilium() {
        DataConnection om = http("om", "https://catalog.shared.operator.com");
        om.setAddress("10.0.240.3");
        RunConnections.Destinations d = RunConnections.of(List.of(om, http("api", "https://api.example.fr")));
        assertThat(d.pinned()).containsExactly(new RunConnections.Pinned("catalog.shared.operator.com", "10.0.240.3", 443));
        assertThat(d.fqdns()).containsExactly("api.example.fr");
        assertThat(d.hostPorts()).isEmpty();
        RunConnections.requireFqdnSupport(List.of(om), false);
        assertThatThrownBy(() -> RunConnections.requireFqdnSupport(List.of(om, http("api", "https://api.example.fr")), false))
                .isInstanceOf(FeatureDisabledException.class);
        DataConnection port = http("p", "http://catalog.shared.operator.com:8585");
        port.setAddress("10.0.240.3");
        assertThat(RunConnections.of(List.of(port)).pinned()).extracting(RunConnections.Pinned::port).containsExactly(8585);
    }
}
