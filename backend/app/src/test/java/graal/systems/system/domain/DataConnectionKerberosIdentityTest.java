package graal.systems.system.domain;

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
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import graal.systems.system.ConnectionTestResult;
import graal.systems.system.DataConnection;
import graal.systems.system.KerberosIdentity;
import graal.systems.system.KerberosProjection;
import graal.systems.system.KerberosRealm;
import graal.systems.system.LowCodeCredentials;
import graal.systems.system.ManagedKdc;
import graal.systems.system.Project;
import graal.systems.system.adapter.ConnectionProbeAdapter;
import graal.systems.system.adapter.DataConnectionRepositoryAdapter;
import graal.systems.system.adapter.KerberosIdentityRepositoryAdapter;
import graal.systems.system.port.ConnectionTestRunInputPort;
import graal.systems.system.port.ManagedKdcManagerInputPort;
import graal.systems.system.port.SecretManagerInputPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * ADR 0114, lot K2 (PR 3): the PROJECTION of a Kerberos identity onto a connection read for a run
 * ({@code DataConnectionManager#internalFindConnections}) — explicit (keytab, password, managed), implicit
 * (earlier connection), realms of service principals resolved by (tenant, name), never written or returned — and
 * testing such a connection through the ephemeral run probe (lot K4), the key opened under the CALLER's
 * permission.
 */
class DataConnectionKerberosIdentityTest {

    private final Tenant tenant = new Tenant();
    private final Project project = new Project();
    private DataConnectionRepositoryAdapter repository;
    private KerberosIdentityRepositoryAdapter identities;
    private ManagedKdcManagerInputPort kdcs;
    private SecretManagerInputPort secrets;
    private RbacService rbac;
    private ConnectionTestRunInputPort inRun;
    private DataConnectionManager manager;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        this.tenant.setId("t-1");
        this.project.setId("p-1");
        this.repository = mock(DataConnectionRepositoryAdapter.class);
        this.identities = mock(KerberosIdentityRepositoryAdapter.class);
        this.kdcs = mock(ManagedKdcManagerInputPort.class);
        this.secrets = mock(SecretManagerInputPort.class);
        this.rbac = mock(RbacService.class);
        when(this.rbac.doIfPermission(any(Tenant.class), any(Scope.class), any(Mono.class))).thenAnswer(inv -> inv.getArgument(2));
        ConnectionProbeAdapter probe = mock(ConnectionProbeAdapter.class);
        when(probe.supports(any())).thenReturn(true);
        this.manager = new DataConnectionManager(this.repository, List.of(probe), this.secrets, null, this.rbac, null);
        this.manager.setKerberosIdentities(this.identities);
        ObjectProvider<ManagedKdcManagerInputPort> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(this.kdcs);
        this.manager.setManagedKdcs(provider);
        this.inRun = mock(ConnectionTestRunInputPort.class);
        ConnectionTestResult ok = new ConnectionTestResult();
        ok.setOk(true);
        when(this.inRun.test(any(), any(), any(), any(), any())).thenReturn(Mono.just(ok));
        this.manager.setConnectionTestRuns(this.inRun);

        ManagedKdc kdc = new ManagedKdc();
        kdc.setId("kdc-1");
        kdc.setRealm("ACME.GRAAL");
        kdc.setHost("kdc-abc.team-data.svc.cluster.local");
        when(this.kdcs.locate(this.tenant)).thenReturn(Mono.just(kdc));
        KerberosRealm ad = new KerberosRealm();
        ad.setId("realm-ad");
        ad.setName("AD.ACME.FR");
        ad.setKdcs(List.of("dc1.ad.acme.fr", "dc2.ad.acme.fr:88"));
        ad.setCapaths(Map.of("ACME.GRAAL", "."));
        KerberosRealm partner = new KerberosRealm();
        partner.setId("realm-p");
        partner.setName("PARTNER.FR");
        partner.setKdcs(List.of("kdc.partner.fr"));
        when(this.identities.findRealms("t-1")).thenReturn(Flux.just(ad, partner));
        when(this.identities.findIdentityInTenant(eq("t-1"), any())).thenReturn(Mono.empty());
        identity("i-keytab", "p-1", KerberosIdentity.KEYTAB, "svc-graal@AD.ACME.FR", "realm-ad", "kt-1");
        identity("i-password", "p-1", KerberosIdentity.PASSWORD, "svc-graal@AD.ACME.FR", "realm-ad", "pw-1");
        identity("i-managed", "p-1", KerberosIdentity.MANAGED, null, null, null);
        identity("i-other-project", "p-2", KerberosIdentity.KEYTAB, "svc-graal@AD.ACME.FR", "realm-ad", "kt-2");
        identity("i-k3", "p-1", KerberosIdentity.CLUSTER_SECRET, "svc-graal@AD.ACME.FR", "realm-ad", null);
        clusterSecret("i-k3-keytab", KerberosIdentity.CONTENT_KEYTAB);
        clusterSecret("i-k3-tokens", KerberosIdentity.CONTENT_DELEGATION_TOKEN);
    }

    /** ADR 0114, lot K3: a complete cluster-secret identity (infrastructure, name and key of the Secret). */
    private void clusterSecret(String id, String content) {
        KerberosIdentity i = new KerberosIdentity();
        i.setId(id);
        i.setTenantId("t-1");
        i.setProjectId("p-1");
        i.setSource(KerberosIdentity.CLUSTER_SECRET);
        i.setPrincipal("svc-graal@AD.ACME.FR");
        i.setRealmId("realm-ad");
        i.setInfrastructureId("infra-c");
        i.setSecretName("svc-graal-keytab");
        i.setSecretKey("keytab");
        i.setContent(content);
        when(this.identities.findIdentityInTenant("t-1", id)).thenReturn(Mono.just(i));
    }

    @Test
    @DisplayName("K3: cluster-secret keytab projected (principal, the realm's KDC, no secret_id); tokens: hdfs only, NO KDC and no service realm; tokens on hive-metastore: not projected (400)")
    void clusterSecretIdentitiesAreProjected() {
        DataConnection keytab = read(hdfs("kt", "i-k3-keytab")).get("kt");
        assertThat(keytab.getKerberosProjection().clusterSecret()).isTrue();
        assertThat(keytab.getKerberosProjection().delegationTokens()).isFalse();
        assertThat(keytab.getKerberosPrincipal()).isEqualTo("svc-graal@AD.ACME.FR");
        assertThat(keytab.getKerberosKdcs()).containsExactly("dc1.ad.acme.fr", "dc2.ad.acme.fr:88");
        assertThat(keytab.getSecretId()).isNull();
        DataConnection toManaged = hdfs("jt", "i-k3-tokens");
        toManaged.setKerberosServicePrincipal("nn/nn.acme.graal@ACME.GRAAL");
        DataConnection tokens = read(toManaged).get("jt");
        assertThat(tokens.getKerberosProjection().delegationTokens()).isTrue();
        assertThat(tokens.getKerberosKdcs()).as("no egress to a KDC").isEmpty();
        assertThat(tokens.getKerberosProjection().serviceRealms()).as("nor a service realm").isEmpty();
        assertThat(graal.systems.system.RunConnections.of(List.of(tokens)).realmKdcs()).isEmpty();
        DataConnection hms = hdfs("hms", "i-k3-tokens");
        hms.setType(DataConnection.HIVE_METASTORE);
        DataConnection unprojected = read(hms).get("hms");
        assertThat(unprojected.getKerberosProjection()).isNull();
        assertThatThrownBy(() -> graal.systems.system.RunConnections.select(List.of("hms"), List.of(unprojected), "p-1"))
                .isInstanceOf(InternalException.class).hasMessageContaining("delegation tokens serve hdfs connections only");
    }

    private void identity(String id, String projectId, String source, String principal, String realmId, String secretId) {
        KerberosIdentity i = new KerberosIdentity();
        i.setId(id);
        i.setTenantId("t-1");
        i.setProjectId(projectId);
        i.setSource(source);
        i.setPrincipal(principal);
        i.setRealmId(realmId);
        i.setSecretId(secretId);
        when(this.identities.findIdentityInTenant("t-1", id)).thenReturn(Mono.just(i));
    }

    private static DataConnection hdfs(String id, String identityId) {
        DataConnection c = new DataConnection();
        c.setId(id);
        c.setProjectId("p-1");
        c.setType(DataConnection.HDFS);
        c.setHost("nn.ad.acme.fr");
        c.setPort(9870);
        c.setKerberosIdentityId(identityId);
        return c;
    }

    private Map<String, DataConnection> read(DataConnection... stored) {
        when(this.repository.findConnections(this.tenant, "p-1")).thenReturn(Flux.just(stored));
        return this.manager.internalFindConnections(this.tenant, "p-1").collectMap(DataConnection::getId).block(Duration.ofSeconds(5));
    }

    @Test
    @DisplayName("explicit keytab: the identity's principal, the declared realm's KDC, NO secret_id; the projection carries identity and realm")
    void keytabIdentityIsProjected() {
        DataConnection stored = hdfs("dl", "i-keytab");
        DataConnection c = read(stored).get("dl");
        assertThat(c.kerberos()).isTrue();
        assertThat(c.getKerberosPrincipal()).isEqualTo("svc-graal@AD.ACME.FR");
        assertThat(c.getKerberosKdcs()).containsExactly("dc1.ad.acme.fr", "dc2.ad.acme.fr:88");
        assertThat(c.getSecretId()).as("the key is only opened at launch, under the job's identity").isNull();
        assertThat(c.effectiveServicePrincipal()).isEqualTo("nn/_HOST@AD.ACME.FR");
        KerberosProjection p = c.getKerberosProjection();
        assertThat(p.explicit()).isTrue();
        assertThat(p.source()).isEqualTo("keytab");
        assertThat(p.identity().getSecretId()).isEqualTo("kt-1");
        assertThat(p.realm().getName()).isEqualTo("AD.ACME.FR");
        assertThat(p.serviceRealms()).isEmpty();
        // Nothing is written: the stored connection is intact.
        assertThat(stored.getKerberosPrincipal()).isNull();
        assertThat(stored.getKerberosProjection()).isNull();
    }

    @Test
    @DisplayName("explicit password: same projection, source password")
    void passwordIdentityIsProjected() {
        DataConnection c = read(hdfs("dl", "i-password")).get("dl");
        assertThat(c.getKerberosProjection().password()).isTrue();
        assertThat(c.getKerberosPrincipal()).isEqualTo("svc-graal@AD.ACME.FR");
    }

    @Test
    @DisplayName("explicit managed: run/<project>@realm of the managed KDC, kerberos_managed in memory, realm = projection of the managed KDC")
    void managedIdentityIsProjected() {
        DataConnection c = read(hdfs("m", "i-managed")).get("m");
        assertThat(c.managedKerberos()).isTrue();
        assertThat(c.getKerberosPrincipal()).isEqualTo("run/p-1@ACME.GRAAL");
        assertThat(c.getKerberosKdcs()).containsExactly("kdc-abc.team-data.svc.cluster.local:88");
        assertThat(c.getKerberosProjection().realm().isManaged()).isTrue();
        when(this.kdcs.locate(this.tenant)).thenReturn(Mono.empty());
        DataConnection noKdc = read(hdfs("m", "i-managed")).get("m");
        assertThat(noKdc.managedKerberos()).isTrue();
        assertThat(noKdc.kerberos()).as("without a managed KDC: KerberosConnections names it (KDC_NOT_FOUND)").isFalse();
    }

    @Test
    @DisplayName("NOT projected: identity not found, from ANOTHER project, incomplete cluster-secret — never a principal set")
    void foreignOrUnknownIdentitiesAreNotProjected() {
        Map<String, DataConnection> all = read(hdfs("absent", "i-absent"), hdfs("other", "i-other-project"), hdfs("k3", "i-k3"));
        for (DataConnection c : all.values()) {
            assertThat(c.getKerberosProjection()).as(c.getId()).isNull();
            assertThat(c.kerberos()).as(c.getId()).isFalse();
        }
        assertThatThrownBy(() -> graal.systems.system.RunConnections.select(List.of("other"), List.copyOf(all.values()), "p-1"))
                .isInstanceOf(InternalException.class).hasMessageContaining("RUN_CONNECTION_INVALID");
    }

    @Test
    @DisplayName("realms of the SERVICE principals: declared or managed, resolved by name; unknown: nothing; an older connection too (implicit)")
    void serviceRealmsAreResolvedByName() {
        DataConnection toManaged = hdfs("vers-managed", "i-keytab");
        toManaged.setKerberosServicePrincipal("nn/nn.team-data.svc.cluster.local@ACME.GRAAL");
        DataConnection legacy = hdfs("old", null);
        legacy.setKerberosPrincipal("svc@EXAMPLE.COM");
        legacy.setKerberosKdcs(List.of("kdc.example.com"));
        legacy.setSecretId("kt-legacy");
        legacy.setKerberosServicePrincipal("nn/nn.partner.fr@PARTNER.FR");
        DataConnection unknown = hdfs("unknown", "i-keytab");
        unknown.setKerberosServicePrincipal("nn/x@NULL.PART");
        Map<String, DataConnection> all = read(toManaged, legacy, unknown);
        assertThat(all.get("vers-managed").getKerberosProjection().serviceRealms()).singleElement()
                .satisfies(r -> assertThat(r.isManaged()).isTrue());
        assertThat(all.get("old").getKerberosProjection().explicit()).isFalse();
        assertThat(all.get("old").getKerberosProjection().serviceRealms()).extracting(KerberosRealm::getName).containsExactly("PARTNER.FR");
        assertThat(all.get("old").getSecretId()).as("an older connection keeps its secret").isEqualTo("kt-legacy");
        assertThat(all.get("unknown").getKerberosProjection().serviceRealms()).isEmpty();
    }

    @Test
    @DisplayName("the projection is never rendered as JSON (transient, @JsonIgnore), nor compared")
    void projectionIsNeverSerialized() {
        DataConnection c = read(hdfs("dl", "i-keytab")).get("dl");
        JsonMapper mapper = JsonMapper.builder().addMixIn(DataConnection.class, graal.systems.system.json.DataConnectionMixin.class).build();
        String json = mapper.writeValueAsString(c);
        assertThat(json).doesNotContain("projection", "kt-1", "realm-ad").contains("kerberos_identity_id");
        DataConnection copy = hdfs("dl", "i-keytab");
        copy.setKerberosPrincipal(c.getKerberosPrincipal());
        copy.setKerberosKdcs(c.getKerberosKdcs());
        assertThat(copy).isEqualTo(c);
    }

    private Secret secret(String id, Map<String, String> labels) {
        Secret s = new Secret();
        s.setId(id);
        s.setData(Base64.getEncoder().encodeToString("key".getBytes()));
        s.setLabels(labels);
        return s;
    }

    @Test
    @DisplayName("test of a connection with a keytab identity: the ephemeral run's probe, PROJECTED connection, key opened for the CALLER (/secret/read, labels)")
    void identityConnectionIsTestedByTheProbeRun() {
        DataConnection stored = hdfs("dl", "i-keytab");
        when(this.repository.findConnectionById(this.tenant, "p-1", "dl")).thenReturn(Mono.just(stored));
        when(this.repository.findConnections(this.tenant, "p-1")).thenReturn(Flux.just(stored));
        when(this.secrets.findSecretById(any(), eq("kt-1"))).thenReturn(Mono.just(secret("kt-1", Map.of(LowCodeCredentials.PROJECT_LABEL, "p-1",
                LowCodeCredentials.SECRET_KEYTAB_LABEL, "true", LowCodeCredentials.SECRET_REALM_LABEL, "AD.ACME.FR"))));
        ConnectionTestResult r = this.manager.testConnection(this.tenant, this.project, "dl", "infra-b").block(Duration.ofSeconds(5));
        assertThat(r.isOk()).isTrue();
        ArgumentCaptor<DataConnection> tested = ArgumentCaptor.forClass(DataConnection.class);
        verify(this.inRun).test(eq(this.tenant), eq(this.project), tested.capture(), eq(Base64.getEncoder().encodeToString("key".getBytes())), eq("infra-b"));
        assertThat(tested.getValue().getKerberosPrincipal()).isEqualTo("svc-graal@AD.ACME.FR");
        assertThat(tested.getValue().getKerberosProjection().explicit()).isTrue();
        verify(this.rbac).doIfPermission(eq(this.tenant), eq(Scope.of(CommonActions.SECRET, "kt-1", CommonActions.SECRET_READ)), any(Mono.class));
    }

    @Test
    @DisplayName("test: the caller without /secret/read on the identity's key → 403, no run; wrong realm label → 400, no run")
    @SuppressWarnings("unchecked")
    void identityTestNeedsTheCallersRightOnTheKey() {
        DataConnection stored = hdfs("dl", "i-keytab");
        when(this.repository.findConnectionById(this.tenant, "p-1", "dl")).thenReturn(Mono.just(stored));
        when(this.repository.findConnections(this.tenant, "p-1")).thenReturn(Flux.just(stored));
        when(this.rbac.doIfPermission(any(Tenant.class), eq(Scope.of(CommonActions.SECRET, "kt-1", CommonActions.SECRET_READ)), any(Mono.class)))
                .thenReturn(Mono.error(new org.springframework.security.access.AccessDeniedException("403")));
        assertThatThrownBy(() -> this.manager.testConnection(this.tenant, this.project, "dl", null).block())
                .isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
        verify(this.inRun, never()).test(any(), any(), any(), any(), any());

        when(this.rbac.doIfPermission(any(Tenant.class), eq(Scope.of(CommonActions.SECRET, "kt-1", CommonActions.SECRET_READ)), any(Mono.class)))
                .thenAnswer(inv -> inv.getArgument(2));
        when(this.secrets.findSecretById(any(), eq("kt-1"))).thenReturn(Mono.just(secret("kt-1", Map.of(LowCodeCredentials.PROJECT_LABEL, "p-1",
                LowCodeCredentials.SECRET_KEYTAB_LABEL, "true", LowCodeCredentials.SECRET_REALM_LABEL, "OTHER.FR"))));
        assertThatThrownBy(() -> this.manager.testConnection(this.tenant, this.project, "dl", null).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("CONNECTION_SECRET").hasMessageContaining("kerberos-realm");
        verify(this.inRun, never()).test(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("test of a managed identity: run/<project>, no key; identity not projected: 400, never a simple authentication")
    void managedAndUnprojectedIdentityTests() {
        DataConnection managed = hdfs("m", "i-managed");
        when(this.repository.findConnectionById(this.tenant, "p-1", "m")).thenReturn(Mono.just(managed));
        when(this.repository.findConnections(this.tenant, "p-1")).thenReturn(Flux.just(managed));
        assertThat(this.manager.testConnection(this.tenant, this.project, "m", null).block(Duration.ofSeconds(5)).isOk()).isTrue();
        verify(this.inRun).test(eq(this.tenant), eq(this.project), any(), eq(null), eq(null));

        DataConnection foreign = hdfs("other", "i-other-project");
        when(this.repository.findConnectionById(this.tenant, "p-1", "other")).thenReturn(Mono.just(foreign));
        when(this.repository.findConnections(this.tenant, "p-1")).thenReturn(Flux.just(foreign));
        assertThatThrownBy(() -> this.manager.testConnection(this.tenant, this.project, "other", null).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("CONNECTION_INVALID");
    }
}
