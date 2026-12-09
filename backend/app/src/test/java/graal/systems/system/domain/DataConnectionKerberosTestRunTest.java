package graal.systems.system.domain;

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
import graal.systems.core.Tenant;
import graal.systems.security.rbac.RbacService;
import graal.systems.system.ConnectionInspectRequest;
import graal.systems.system.ConnectionTestResult;
import graal.systems.system.DataConnection;
import graal.systems.system.ManagedKdc;
import graal.systems.system.Project;
import graal.systems.system.adapter.ConnectionProbeAdapter;
import graal.systems.system.adapter.DataConnectionRepositoryAdapter;
import graal.systems.system.port.ConnectionTestRunInputPort;
import graal.systems.system.port.ManagedKdcManagerInputPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * ADR 0114, lot K4 (2026-11-25) : le test d'une connexion kerbérisée ne passe plus par graal-api — le 501
 * {@code connection.kerberos-managed.test} et le 501 {@code connection.kafka} deviennent un vrai test par un run, même
 * quand {@code test-in-run} est coupé pour {@code http} ; l'inspection et la récolte d'une connexion kerbérisée sont
 * coupées (501 nommés) ; aucune sonde de graal-api n'est jamais appelée.
 */
class DataConnectionKerberosTestRunTest {

    private final Tenant tenant = new Tenant();
    private final Project project = new Project();
    private DataConnectionRepositoryAdapter repository;
    private ConnectionProbeAdapter probe;
    private ConnectionTestRunInputPort inRun;
    private ManagedKdcManagerInputPort kdcs;
    private DataConnectionManager manager;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        this.tenant.setId("t-1");
        this.project.setId("p-1");
        this.repository = mock(DataConnectionRepositoryAdapter.class);
        this.probe = mock(ConnectionProbeAdapter.class);
        when(this.probe.supports(any())).thenReturn(true);
        RbacService rbac = mock(RbacService.class);
        when(rbac.doIfPermission(any(Tenant.class), any(graal.systems.security.rbac.Scope.class), any(Mono.class)))
                .thenAnswer(inv -> inv.getArgument(2));
        this.manager = new DataConnectionManager(this.repository, List.of(this.probe), null, null, rbac, null);
        this.inRun = mock(ConnectionTestRunInputPort.class);
        when(this.inRun.enabled()).thenReturn(false);
        ConnectionTestResult ok = new ConnectionTestResult();
        ok.setOk(true);
        when(this.inRun.test(any(), any(), any(), any(), any())).thenReturn(Mono.just(ok));
        this.manager.setConnectionTestRuns(this.inRun);
        this.kdcs = mock(ManagedKdcManagerInputPort.class);
        ObjectProvider<ManagedKdcManagerInputPort> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(this.kdcs);
        this.manager.setManagedKdcs(provider);
    }

    private DataConnection stored(String type) {
        DataConnection c = new DataConnection();
        c.setId("conn-k");
        c.setProjectId("p-1");
        c.setType(type);
        c.setHost("broker.equipe-data.svc.cluster.local");
        c.setKerberosManaged(true);
        when(this.repository.findConnectionById(this.tenant, "p-1", "conn-k")).thenReturn(Mono.just(c));
        return c;
    }

    @Test
    @DisplayName("kafka kerberos_managed : un run, sous l'identité run/<projet> du KDC géré, sur l'infrastructure demandée")
    void managedKafkaIsTestedByARun() {
        stored(DataConnection.KAFKA);
        ManagedKdc kdc = new ManagedKdc();
        kdc.setRealm("ENERGIE-DEMO.GRAAL");
        kdc.setHost("kdc-abc.equipe-data.svc.cluster.local");
        when(this.kdcs.locate(this.tenant)).thenReturn(Mono.just(kdc));

        ConnectionTestResult r = this.manager.testConnection(this.tenant, this.project, "conn-k", "infra-b").block(Duration.ofSeconds(5));

        assertThat(r.isOk()).isTrue();
        ArgumentCaptor<DataConnection> tested = ArgumentCaptor.forClass(DataConnection.class);
        verify(this.inRun).test(eq(this.tenant), eq(this.project), tested.capture(), isNull(), eq("infra-b"));
        assertThat(tested.getValue().getKerberosPrincipal()).isEqualTo("run/p-1@ENERGIE-DEMO.GRAAL");
        assertThat(tested.getValue().getKerberosKdcs()).containsExactly(kdc.kdcAddress());
        verify(this.probe, org.mockito.Mockito.never()).test(any(), any());
    }

    @Test
    @DisplayName("kerberos_managed sans KDC géré : 400 KERBEROS_KDC_NOT_FOUND, aucun run")
    void managedWithoutKdc() {
        stored(DataConnection.HDFS);
        when(this.kdcs.locate(this.tenant)).thenReturn(Mono.empty());
        assertThatThrownBy(() -> this.manager.testConnection(this.tenant, this.project, "conn-k").block())
                .isInstanceOf(InternalException.class).hasMessageContaining("KDC");
        verify(this.inRun, org.mockito.Mockito.never()).test(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("keytab du coffre sans secret_id : 400 nommé, aucun run")
    void vaultKeytabWithoutSecret() {
        DataConnection c = stored(DataConnection.HDFS);
        c.setKerberosManaged(null);
        c.setKerberosPrincipal("svc@EXAMPLE.COM");
        assertThatThrownBy(() -> this.manager.testConnection(this.tenant, this.project, "conn-k").block())
                .isInstanceOf(InternalException.class).hasMessageContaining("secret_id");
        verify(this.inRun, org.mockito.Mockito.never()).test(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("K2 : une connexion à kerberos_identity_id n'est jamais testée en authentification simple — non projetée (pas d'identité lisible) : 400, inspection 501")
    void kerberosIdentityConnectionIsNeverTestedSimple() {
        DataConnection c = stored(DataConnection.HDFS);
        c.setKerberosManaged(null);
        c.setKerberosIdentityId("identite-k2");
        when(this.repository.findConnections(this.tenant, "p-1")).thenReturn(reactor.core.publisher.Flux.just(c));
        when(this.kdcs.locate(this.tenant)).thenReturn(Mono.empty());
        assertThatThrownBy(() -> this.manager.testConnection(this.tenant, this.project, "conn-k").block())
                .isInstanceOf(InternalException.class).hasMessageContaining("CONNECTION_INVALID").hasMessageContaining("kerberos_identity_id");
        assertThatThrownBy(() -> this.manager.inspectConnection(this.tenant, this.project, "conn-k",
                Mono.just(new ConnectionInspectRequest())).block())
                .isInstanceOf(FeatureDisabledException.class).hasMessageContaining(DataConnectionManager.KERBEROS_INSPECT);
        verify(this.inRun, org.mockito.Mockito.never()).test(any(), any(), any(), any(), any());
        verify(this.probe, org.mockito.Mockito.never()).test(any(), any());
    }

    @Test
    @DisplayName("inspection d'une connexion kerbérisée : 501 connection.kerberos.inspect, aucune sonde de graal-api")
    void inspectionIsCut() {
        stored(DataConnection.HIVE_METASTORE);
        assertThatThrownBy(() -> this.manager.inspectConnection(this.tenant, this.project, "conn-k",
                Mono.just(new ConnectionInspectRequest())).block())
                .isInstanceOf(FeatureDisabledException.class).hasMessageContaining(DataConnectionManager.KERBEROS_INSPECT);
        verifyNoInteractions(this.kdcs);
        verify(this.probe, org.mockito.Mockito.never()).inspect(any(), any(), any(), org.mockito.ArgumentMatchers.anyInt());
    }

    @Test
    @DisplayName("récolte du catalogue d'un métastore kerbérisé : 501 connection.kerberos.catalog")
    void harvestIsCut() {
        DataConnection c = stored(DataConnection.HIVE_METASTORE);
        c.setCatalogSync(true);
        assertThatThrownBy(() -> this.manager.internalHarvest(this.tenant, "p-1", "conn-k", 10).block())
                .isInstanceOf(FeatureDisabledException.class).hasMessageContaining(DataConnectionManager.KERBEROS_CATALOG);
    }
}
