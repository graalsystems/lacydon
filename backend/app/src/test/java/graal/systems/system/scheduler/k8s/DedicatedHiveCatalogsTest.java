package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import graal.systems.core.Secret;
import graal.systems.core.Tenant;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import graal.systems.system.DataConnection;
import graal.systems.system.HiveCatalog;
import graal.systems.system.LowCodeCredentials;
import graal.systems.system.port.DataConnectionManagerInputPort;
import graal.systems.system.port.SecretManagerInputPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.ObjectProvider;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

/**
 * The hive catalog of a dedicated Trino (ADR 0106, lot H2c): permission on the project, types, one identity,
 * linked keytab.
 */
class DedicatedHiveCatalogsTest {

    private static DataConnection connection(String id, String type, String host, String principal) {
        DataConnection c = new DataConnection();
        c.setId(id);
        c.setType(type);
        c.setHost(host);
        if (principal != null) {
            c.setKerberosPrincipal(principal);
            c.setKerberosKdcs(List.of("kdc.lac.internal"));
            c.setSecretId("keytab-" + id);
        }
        return c;
    }

    private static Secret keytab(String host, boolean labelled) {
        Secret s = new Secret();
        s.setData("S0VZVEFC");
        s.setLabels(labelled
                ? Map.of(LowCodeCredentials.PROJECT_LABEL, "project", LowCodeCredentials.SECRET_HOST_LABEL, host, LowCodeCredentials.SECRET_KEYTAB_LABEL, "true")
                : Map.of(LowCodeCredentials.PROJECT_LABEL, "project", LowCodeCredentials.SECRET_HOST_LABEL, host));
        return s;
    }

    @SuppressWarnings("unchecked")
    private static DedicatedHiveCatalogs catalogs(boolean projectEdit, Secret secret, DataConnection... all) {
        DataConnectionManagerInputPort port = Mockito.mock(DataConnectionManagerInputPort.class);
        when(port.internalFindConnections(any(), eq("project"))).thenReturn(Flux.just(all));
        ObjectProvider<DataConnectionManagerInputPort> provider = Mockito.mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(port);
        SecretManagerInputPort secrets = Mockito.mock(SecretManagerInputPort.class);
        when(secrets.findSecretById(any(), any())).thenReturn(secret == null ? Mono.empty() : Mono.just(secret));
        RbacService rbac = Mockito.mock(RbacService.class);
        when(rbac.doIfPermission(any(Tenant.class), any(Scope.class), any(Mono.class))).thenAnswer(i -> projectEdit
                ? i.getArgument(2) : Mono.error(graal.systems.system.StandardErrorCodes.UNAUTHORIZED.wrapAsException("no")));
        return new DedicatedHiveCatalogs(provider, secrets, rbac, "");
    }

    private static HiveCatalog catalog(String hdfs) {
        HiveCatalog c = new HiveCatalog();
        c.setProjectId("project");
        c.setMetastoreConnectionId("hms");
        c.setHdfsConnectionId(hdfs);
        return c;
    }

    @Test
    @DisplayName("a single identity: same principal, SAME keytab, same KDCs — otherwise 400; the keytab must carry its label")
    void oneIdentityAndALabelledKeytab() {
        DataConnection hms = connection("hms", DataConnection.HIVE_METASTORE, "hms.lac.internal", "graal-svc@LAC.INTERNAL");
        DataConnection lac = connection("lac", DataConnection.HDFS, "nn.lac.internal", "graal-svc@LAC.INTERNAL");
        assertThatThrownBy(() -> catalogs(true, keytab("hms.lac.internal:9083", true), hms, lac)
                .authorizeAndResolve(new Tenant(), catalog("lac")).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("one Kerberos identity");

        lac.setSecretId(hms.getSecretId());
        DedicatedHiveCatalogs.Resolved r = catalogs(true, keytab("hms.lac.internal:9083", true), hms, lac)
                .authorizeAndResolve(new Tenant(), catalog("lac")).block(Duration.ofSeconds(5));
        assertThat(r.keytab()).isEqualTo("S0VZVEFC");
        assertThat(r.toString()).doesNotContain("S0VZVEFC");
        assertThat(r.destinations()).contains("hms.lac.internal:9083", "kdc.lac.internal:88", "nn.lac.internal:9870", "nn.lac.internal:8020");
        assertThat(r.model()).containsEntry("metastoreUri", "thrift://hms.lac.internal:9083").containsEntry("hdfs", true);

        assertThatThrownBy(() -> catalogs(true, keytab("hms.lac.internal:9083", false), hms, lac)
                .authorizeAndResolve(new Tenant(), catalog("lac")).block())
                .as("a secret without the keytab label").hasMessageContaining("labelled");
    }

    @Test
    @DisplayName("without the permission to write the project: refused before any read; a wrong connection type: 400")
    void rightsAndTypes() {
        DataConnection hms = connection("hms", DataConnection.HIVE_METASTORE, "hms.lac.internal", null);
        assertThatThrownBy(() -> catalogs(false, null, hms).authorizeAndResolve(new Tenant(), catalog(null)).block())
                .hasMessageContaining("UNAUTHORIZED");
        DedicatedHiveCatalogs.Resolved simple = catalogs(true, null, hms).authorizeAndResolve(new Tenant(), catalog(null)).block();
        assertThat(simple.keytab()).isNull();
        assertThat(simple.model()).doesNotContainKey("kerberos").containsEntry("hdfs", false);
        DataConnection notHdfs = connection("lac", DataConnection.SFTP, "sftp.lac.internal", null);
        assertThatThrownBy(() -> catalogs(true, null, hms, notHdfs).authorizeAndResolve(new Tenant(), catalog("lac")).block())
                .hasMessageContaining("must be an hdfs connection");
        DataConnection notMetastore = connection("hms", DataConnection.HDFS, "nn.lac.internal", null);
        assertThatThrownBy(() -> catalogs(true, null, notMetastore).authorizeAndResolve(new Tenant(), catalog(null)).block())
                .hasMessageContaining("must be a hive-metastore connection");
    }

    // --- ADR 0114, lot K2 (PR 3): a Kerberos identity of the project -------------------------------------------------

    private static DataConnection designating(String id, String type, String host, String source) {
        DataConnection c = KerberosIdentityCallersTest.projected(id, type, host);
        c.getKerberosProjection().identity().setSource(source);
        return c;
    }

    private static Secret identityKeytab(String realm) {
        Secret s = new Secret();
        s.setData("S0VZVEFC");
        s.setLabels(Map.of(LowCodeCredentials.PROJECT_LABEL, "project", LowCodeCredentials.SECRET_KEYTAB_LABEL, "true",
                LowCodeCredentials.SECRET_REALM_LABEL, realm));
        return s;
    }

    @Test
    @DisplayName("K2: PASSWORD identity on a dedicated Trino → 400 (Trino's Hive connector wants a keytab); not projected → 400")
    void passwordIdentityServesNoDedicatedEngine() {
        DataConnection hms = designating("hms", DataConnection.HIVE_METASTORE, "hms.ad.acme.fr", "password");
        assertThatThrownBy(() -> catalogs(true, identityKeytab("AD.ACME.FR"), hms).authorizeAndResolve(new Tenant(), catalog(null)).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("DATAWAREHOUSE_INVALID").hasMessageContaining("source password");
        // ADR 0114, K3: a cluster-secret identity only serves the runs of its infrastructure, never a dedicated engine.
        DataConnection inCluster = designating("hms", DataConnection.HIVE_METASTORE, "hms.ad.acme.fr", "cluster-secret");
        assertThatThrownBy(() -> catalogs(true, identityKeytab("AD.ACME.FR"), inCluster).authorizeAndResolve(new Tenant(), catalog(null)).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("DATAWAREHOUSE_INVALID").hasMessageContaining("source cluster-secret");
        DataConnection unprojected = connection("hms", DataConnection.HIVE_METASTORE, "hms.ad.acme.fr", null);
        unprojected.setKerberosIdentityId("i-absent");
        assertThatThrownBy(() -> catalogs(true, null, unprojected).authorizeAndResolve(new Tenant(), catalog(null)).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("DATAWAREHOUSE_INVALID").hasMessageContaining("kerberos_identity_id");
    }

    @Test
    @DisplayName("K2: KEYTAB identity on a dedicated Trino — the IDENTITY's keytab (project, keytab label, label of ITS realm), realm's KDC separately")
    void keytabIdentityServesADedicatedEngine() {
        DataConnection hms = designating("hms", DataConnection.HIVE_METASTORE, "hms.ad.acme.fr", "keytab");
        DedicatedHiveCatalogs.Resolved r = catalogs(true, identityKeytab("AD.ACME.FR"), hms).authorizeAndResolve(new Tenant(), catalog(null))
                .block(Duration.ofSeconds(5));
        assertThat(r.keytab()).isEqualTo("S0VZVEFC");
        assertThat(r.realmKdcs()).containsExactly("dc1.ad.acme.fr:88");
        assertThat(r.destinations()).contains("hms.ad.acme.fr:9083").doesNotContain("dc1.ad.acme.fr:88");
        assertThatThrownBy(() -> catalogs(true, identityKeytab("OTHER.FR"), hms).authorizeAndResolve(new Tenant(), catalog(null)).block())
                .as("the secret's realm label is not that of the identity").hasMessageContaining("kerberos-realm=AD.ACME.FR");
    }

    @Test
    @DisplayName("K2 (review of #941, no. 1): the requester without /secret/read on the identity's keytab is refused, nothing is read")
    @SuppressWarnings("unchecked")
    void requesterNeedsSecretReadOnTheIdentityKeytab() {
        DataConnection hms = designating("hms", DataConnection.HIVE_METASTORE, "hms.ad.acme.fr", "keytab");
        DataConnectionManagerInputPort port = Mockito.mock(DataConnectionManagerInputPort.class);
        when(port.internalFindConnections(any(), eq("project"))).thenReturn(Flux.just(hms));
        ObjectProvider<DataConnectionManagerInputPort> provider = Mockito.mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(port);
        SecretManagerInputPort secrets = Mockito.mock(SecretManagerInputPort.class);
        RbacService rbac = Mockito.mock(RbacService.class);
        when(rbac.doIfPermission(any(Tenant.class), any(Scope.class), any(Mono.class))).thenAnswer(i -> {
            Scope scope = i.getArgument(1);
            return scope.equals(Scope.of(graal.systems.security.rbac.CommonActions.SECRET, "kt-1", graal.systems.security.rbac.CommonActions.SECRET_READ))
                    ? Mono.error(graal.systems.system.StandardErrorCodes.UNAUTHORIZED.wrapAsException("no")) : i.getArgument(2);
        });
        assertThatThrownBy(() -> new DedicatedHiveCatalogs(provider, secrets, rbac, "").authorizeAndResolve(new Tenant(), catalog(null)).block())
                .hasMessageContaining("UNAUTHORIZED");
        Mockito.verifyNoInteractions(secrets);
    }
}
