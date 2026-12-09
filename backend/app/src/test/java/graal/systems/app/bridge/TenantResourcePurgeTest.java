package graal.systems.app.bridge;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.system.DataConnection;
import graal.systems.system.DataWarehouse;
import graal.systems.system.Job;
import graal.systems.system.Project;
import graal.systems.core.Secret;
import graal.systems.system.Workflow;
import graal.systems.system.port.DataConnectionManagerInputPort;
import graal.systems.system.port.DataWarehouseManagerInputPort;
import graal.systems.system.port.InfrastructureManagerInputPort;
import graal.systems.system.port.JobManagerInputPort;
import graal.systems.system.port.ProjectManagerInputPort;
import graal.systems.system.port.SecretManagerInputPort;
import graal.systems.system.port.WorkflowManagerInputPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.mockito.Mockito;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.domain.PageImpl;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.util.List;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;

/** 2026-11-03 : supprimer un locataire retire aussi ses ressources (client360 en laissait 49, retirées à la main). */
class TenantResourcePurgeTest {

    private final Tenant tenant = new Tenant();
    private final Project project = new Project();
    private WorkflowManagerInputPort workflows;
    private JobManagerInputPort jobs;
    private DataWarehouseManagerInputPort warehouses;
    private DataConnectionManagerInputPort connections;
    private ProjectManagerInputPort projects;
    private SecretManagerInputPort secrets;
    private InfrastructureManagerInputPort infrastructures;
    private graal.systems.system.port.ManagedKdcManagerInputPort kdcs;
    private graal.systems.system.port.KerberosIdentityManagerInputPort realms;

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T port) {
        ObjectProvider<T> provider = Mockito.mock(ObjectProvider.class);
        Mockito.when(provider.getIfAvailable()).thenReturn(port);
        return provider;
    }

    private TenantResourcePurge purge() {
        return new TenantResourcePurge(provider(this.workflows), provider(this.jobs), provider(this.warehouses),
                provider(this.connections), provider(this.projects), provider(this.secrets), provider(this.infrastructures),
                provider(this.kdcs), provider(this.realms));
    }

    private static <T> T with(T object, String id) {
        try {
            object.getClass().getMethod("setId", String.class).invoke(object, id);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
        return object;
    }

    @BeforeEach
    void setUp() {
        this.tenant.setId("client360");
        this.project.setId("p-1");
        this.workflows = Mockito.mock(WorkflowManagerInputPort.class);
        this.jobs = Mockito.mock(JobManagerInputPort.class);
        this.warehouses = Mockito.mock(DataWarehouseManagerInputPort.class);
        this.connections = Mockito.mock(DataConnectionManagerInputPort.class);
        this.projects = Mockito.mock(ProjectManagerInputPort.class);
        this.secrets = Mockito.mock(SecretManagerInputPort.class);
        this.infrastructures = Mockito.mock(InfrastructureManagerInputPort.class);
        this.kdcs = Mockito.mock(graal.systems.system.port.ManagedKdcManagerInputPort.class);
        Mockito.when(this.kdcs.deleteKdc(this.tenant)).thenReturn(Mono.just(Boolean.TRUE));
        this.realms = Mockito.mock(graal.systems.system.port.KerberosIdentityManagerInputPort.class);
        graal.systems.system.KerberosRealm declared = new graal.systems.system.KerberosRealm();
        declared.setId("r-1");
        graal.systems.system.KerberosRealm managed = new graal.systems.system.KerberosRealm();
        managed.setId("kdc-1");
        managed.setManaged(true);
        Mockito.when(this.realms.findRealms(this.tenant)).thenReturn(Flux.just(declared, managed));
        Mockito.when(this.realms.deleteRealm(eq(this.tenant), any())).thenReturn(Mono.just(Boolean.TRUE));
        Mockito.when(this.realms.internalPurgeTenantIdentities(this.tenant)).thenReturn(Mono.just(2L));

        Mockito.when(this.workflows.findWorkflows(eq(this.tenant), any()))
                .thenReturn(Mono.just(new PageImpl<>(List.of(with(new Workflow(), "w-1"), with(new Workflow(), "w-2")))));
        Mockito.when(this.workflows.deleteWorkflowById(eq(this.tenant), any())).thenReturn(Mono.empty());
        Mockito.when(this.jobs.findAllJobs(this.tenant, Optional.empty())).thenReturn(Flux.just(with(new Job(), "j-1")));
        Mockito.when(this.jobs.deleteJobByJobId(eq(this.tenant), any())).thenReturn(Mono.empty());
        Mockito.when(this.warehouses.findDataWarehouses(eq(this.tenant), any()))
                .thenReturn(Mono.just(new PageImpl<>(List.of(with(new DataWarehouse(), "dw-1")))));
        Mockito.when(this.warehouses.deleteDataWarehouseById(eq(this.tenant), any(), Mockito.anyBoolean())).thenReturn(Mono.empty());
        Mockito.when(this.projects.findProjects(this.tenant)).thenReturn(Flux.just(this.project));
        Mockito.when(this.projects.deleteProjectById(eq(this.tenant), any())).thenReturn(Mono.empty());
        Mockito.when(this.connections.findConnections(this.tenant, this.project))
                .thenReturn(Flux.just(with(new DataConnection(), "c-1"), with(new DataConnection(), "c-2")));
        Mockito.when(this.connections.deleteConnection(eq(this.tenant), eq(this.project), any())).thenReturn(Mono.empty());
        Mockito.when(this.secrets.findSecrets(this.tenant)).thenReturn(Flux.just(with(new Secret(), "s-1")));
        Mockito.when(this.secrets.deleteSecretById(eq(this.tenant), any())).thenReturn(Mono.empty());
        Mockito.when(this.infrastructures.deletePrivateInfrastructuresOfTenant(this.tenant)).thenReturn(Mono.just(1L));
    }

    @Test
    @DisplayName("tout part, dans l'ordre : workflows, jobs, entrepôts PURGÉS (volumes compris), connexions, projets, realms Kerberos déclarés (jamais la projection du KDC géré), KDC géré, secrets, infrastructures privées")
    void removesEverythingInOrder() {
        StepVerifier.create(purge().purge(this.tenant)).verifyComplete();

        InOrder order = Mockito.inOrder(this.workflows, this.jobs, this.warehouses, this.connections, this.projects, this.realms, this.kdcs, this.secrets, this.infrastructures);
        order.verify(this.workflows).deleteWorkflowById(this.tenant, "w-1");
        order.verify(this.workflows).deleteWorkflowById(this.tenant, "w-2");
        order.verify(this.jobs).deleteJobByJobId(this.tenant, "j-1");
        order.verify(this.warehouses).deleteDataWarehouseById(this.tenant, "dw-1", true);
        order.verify(this.connections).deleteConnection(this.tenant, this.project, "c-1");
        order.verify(this.connections).deleteConnection(this.tenant, this.project, "c-2");
        order.verify(this.projects).deleteProjectById(this.tenant, "p-1");
        // Revue sécurité de #941, n° 3 : TOUTES les identités du locataire, juste avant ses realms.
        order.verify(this.realms).internalPurgeTenantIdentities(this.tenant);
        order.verify(this.realms).deleteRealm(this.tenant, "r-1");
        order.verify(this.kdcs).deleteKdc(this.tenant);
        Mockito.verify(this.realms, Mockito.never()).deleteRealm(this.tenant, "kdc-1");
        order.verify(this.secrets).deleteSecretById(this.tenant, "s-1");
        order.verify(this.infrastructures).deletePrivateInfrastructuresOfTenant(this.tenant);
    }

    @Test
    @DisplayName("un objet qui refuse (projet verrouillé, entrepôt injoignable) n'arrête pas les autres")
    void aFailureIsIsolated() {
        Mockito.when(this.workflows.deleteWorkflowById(this.tenant, "w-1")).thenReturn(Mono.error(new IllegalStateException("refus")));
        Mockito.when(this.warehouses.findDataWarehouses(eq(this.tenant), any())).thenReturn(Mono.error(new IllegalStateException("base")));
        Mockito.when(this.projects.deleteProjectById(this.tenant, "p-1")).thenReturn(Mono.error(new IllegalStateException("PROJECT_LOCKED")));
        Mockito.when(this.kdcs.deleteKdc(this.tenant)).thenReturn(Mono.error(new IllegalStateException("cluster injoignable")));
        Mockito.when(this.realms.internalPurgeTenantIdentities(this.tenant)).thenReturn(Mono.error(new IllegalStateException("base")));

        StepVerifier.create(purge().purge(this.tenant)).verifyComplete();

        Mockito.verify(this.workflows).deleteWorkflowById(this.tenant, "w-2");
        Mockito.verify(this.jobs).deleteJobByJobId(this.tenant, "j-1");
        Mockito.verify(this.secrets).deleteSecretById(this.tenant, "s-1");
        Mockito.verify(this.infrastructures).deletePrivateInfrastructuresOfTenant(this.tenant);
        Mockito.verify(this.realms).deleteRealm(this.tenant, "r-1");
    }

    @Test
    @DisplayName("contexte system coupé (aucun port) : la purge aboutit sans rien faire")
    @SuppressWarnings("unchecked")
    void withoutPortsItCompletes() {
        ObjectProvider<Object> none = Mockito.mock(ObjectProvider.class);
        TenantResourcePurge purge = new TenantResourcePurge((ObjectProvider) none, (ObjectProvider) none, (ObjectProvider) none,
                (ObjectProvider) none, (ObjectProvider) none, (ObjectProvider) none, (ObjectProvider) none, (ObjectProvider) none,
                (ObjectProvider) none);

        StepVerifier.create(purge.purge(this.tenant)).verifyComplete();
    }
}
