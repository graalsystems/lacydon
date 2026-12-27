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
import graal.systems.system.Bucket;
import graal.systems.system.DataStore;
import graal.systems.system.Device;
import graal.systems.system.Endpoint;
import graal.systems.system.Experiment;
import graal.systems.system.Model;
import graal.systems.system.Runtime;
import graal.systems.system.Stream;
import graal.systems.system.Trigger;
import graal.systems.system.Workspace;
import graal.systems.system.port.BucketManagerInputPort;
import graal.systems.system.port.DataStoreManagerInputPort;
import graal.systems.system.port.DeviceManagerInputPort;
import graal.systems.system.port.EndpointManagerInputPort;
import graal.systems.system.port.ExperimentManagerInputPort;
import graal.systems.system.port.ModelManagerInputPort;
import graal.systems.system.port.RuntimeManagerInputPort;
import graal.systems.system.port.StreamManagerInputPort;
import graal.systems.system.port.TriggerManagerInputPort;
import graal.systems.system.port.WorkspaceManagerInputPort;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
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

/** 2026-11-03: deleting a tenant also removes its resources (client360 left 49 behind, removed by hand). */
class TenantResourcePurgeTest {

    private final Tenant tenant = new Tenant();
    private final Project project = new Project();
    private WorkflowManagerInputPort workflows;
    private JobManagerInputPort jobs;
    private DataWarehouseManagerInputPort warehouses;
    private DataConnectionManagerInputPort connections;
    private ProjectManagerInputPort projects;
    private SecretManagerInputPort secrets;
    private graal.systems.system.port.TenantLakeInputPort lake;
    private InfrastructureManagerInputPort infrastructures;
    private graal.systems.system.port.ManagedKdcManagerInputPort kdcs;
    private graal.systems.system.port.KerberosIdentityManagerInputPort realms;
    private TriggerManagerInputPort triggers;
    private RuntimeManagerInputPort runtimes;
    private EndpointManagerInputPort endpoints;
    private StreamManagerInputPort streams;
    private WorkspaceManagerInputPort workspaces;
    private DeviceManagerInputPort devices;
    private DataStoreManagerInputPort dataStores;
    private ModelManagerInputPort models;
    private ExperimentManagerInputPort experiments;
    private BucketManagerInputPort buckets;

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T port) {
        ObjectProvider<T> provider = Mockito.mock(ObjectProvider.class);
        Mockito.when(provider.getIfAvailable()).thenReturn(port);
        return provider;
    }

    private TenantResourcePurge purge() {
        return new TenantResourcePurge(provider(this.triggers), provider(this.workflows), provider(this.jobs),
                provider(this.runtimes), provider(this.endpoints), provider(this.streams), provider(this.workspaces),
                provider(this.devices), provider(this.dataStores), provider(this.warehouses), provider(this.lake), provider(this.models),
                provider(this.experiments), provider(this.buckets), provider(this.connections), provider(this.projects),
                provider(this.secrets), provider(this.infrastructures), provider(this.kdcs), provider(this.realms));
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
        this.lake = Mockito.mock(graal.systems.system.port.TenantLakeInputPort.class);
        Mockito.when(this.lake.forgetTenantLake(this.tenant)).thenReturn(Mono.empty());
        setUpTheOthers();
    }

    private void setUpTheOthers() {
        this.triggers = Mockito.mock(TriggerManagerInputPort.class);
        this.runtimes = Mockito.mock(RuntimeManagerInputPort.class);
        this.endpoints = Mockito.mock(EndpointManagerInputPort.class);
        this.streams = Mockito.mock(StreamManagerInputPort.class);
        this.workspaces = Mockito.mock(WorkspaceManagerInputPort.class);
        this.devices = Mockito.mock(DeviceManagerInputPort.class);
        this.dataStores = Mockito.mock(DataStoreManagerInputPort.class);
        this.models = Mockito.mock(ModelManagerInputPort.class);
        this.experiments = Mockito.mock(ExperimentManagerInputPort.class);
        this.buckets = Mockito.mock(BucketManagerInputPort.class);

        Trigger trigger = Mockito.mock(Trigger.class);
        Mockito.when(trigger.getId()).thenReturn("t-1");
        Mockito.when(this.triggers.findTriggers(this.tenant, "p-1")).thenReturn(Flux.just(trigger));
        Mockito.when(this.triggers.deleteTrigger(eq(this.tenant), any())).thenReturn(Mono.empty());
        Runtime own = with(new Runtime(), "rt-1");
        own.setTenantId("client360");
        Mockito.when(this.runtimes.findRuntimes(this.tenant)).thenReturn(Flux.just(own, with(new Runtime(), "rt-platform")));
        Mockito.when(this.runtimes.deleteRuntimeById(eq(this.tenant), any())).thenReturn(Mono.empty());
        Mockito.when(this.endpoints.findEndpoints(eq(this.tenant), eq(this.project), any())).thenReturn(page(with(new Endpoint(), "e-1")));
        Mockito.when(this.endpoints.deleteEndpointById(eq(this.tenant), eq(this.project), any())).thenReturn(Mono.empty());
        Mockito.when(this.streams.findStreams(eq(this.tenant), any())).thenReturn(page(with(new Stream(), "st-1")));
        Mockito.when(this.streams.deleteStreamById(eq(this.tenant), any())).thenReturn(Mono.empty());
        Mockito.when(this.workspaces.findWorkspaces(eq(this.tenant), any())).thenReturn(page(with(new Workspace(), "ws-1")));
        Mockito.when(this.workspaces.deleteWorkspaceById(eq(this.tenant), any())).thenReturn(Mono.empty());
        Mockito.when(this.devices.findAllDevices(this.tenant)).thenReturn(Flux.just(with(new Device(), "d-1")));
        Mockito.when(this.devices.deleteDeviceById(eq(this.tenant), any())).thenReturn(Mono.empty());
        Mockito.when(this.dataStores.findDataStores(eq(this.tenant), any())).thenReturn(page(with(new DataStore(), "ds-1")));
        Mockito.when(this.dataStores.deleteDataStore(eq(this.tenant), any(), Mockito.anyBoolean())).thenReturn(Mono.empty());
        Mockito.when(this.models.findModels(eq(this.tenant), any(), any())).thenReturn(page(with(new Model(), "m-1")));
        Mockito.when(this.models.deleteModelById(eq(this.tenant), any())).thenReturn(Mono.empty());
        Mockito.when(this.experiments.findExperiments(eq(this.tenant), eq(this.project), any(), any())).thenReturn(page(with(new Experiment(), "x-1")));
        Mockito.when(this.experiments.deleteExperimentById(eq(this.tenant), eq(this.project), any())).thenReturn(Mono.empty());
        Mockito.when(this.buckets.findBuckets(this.tenant)).thenReturn(Flux.just(with(new Bucket(), "b-1")));
        Mockito.when(this.buckets.deleteBucketById(eq(this.tenant), any())).thenReturn(Mono.empty());
    }

    /** One page of one object, then nothing. */
    @SafeVarargs
    private static <T> Mono<Page<T>> page(T... content) {
        return Mono.just(new PageImpl<>(List.of(content)));
    }

    @Test
    @DisplayName("data stores with their volumes, workspaces, endpoints, models and the rest go through their managers; the platform's runtimes stay")
    void whatRunsOrLivesOutsideGoesThroughItsManager() {
        StepVerifier.create(purge().purge(this.tenant)).verifyComplete();

        InOrder order = Mockito.inOrder(this.triggers, this.workflows, this.endpoints, this.dataStores, this.projects);
        order.verify(this.triggers).deleteTrigger(this.tenant, "t-1");
        order.verify(this.workflows).deleteWorkflowById(this.tenant, "w-1");
        order.verify(this.endpoints).deleteEndpointById(this.tenant, this.project, "e-1");
        order.verify(this.dataStores).deleteDataStore(this.tenant, "ds-1", true);
        order.verify(this.projects).deleteProjectById(this.tenant, "p-1");
        Mockito.verify(this.runtimes).deleteRuntimeById(this.tenant, "rt-1");
        Mockito.verify(this.runtimes, Mockito.never()).deleteRuntimeById(this.tenant, "rt-platform");
        Mockito.verify(this.streams).deleteStreamById(this.tenant, "st-1");
        Mockito.verify(this.workspaces).deleteWorkspaceById(this.tenant, "ws-1");
        Mockito.verify(this.devices).deleteDeviceById(this.tenant, "d-1");
        Mockito.verify(this.models).deleteModelById(this.tenant, "m-1");
        Mockito.verify(this.experiments).deleteExperimentById(this.tenant, this.project, "x-1");
        Mockito.verify(this.buckets).deleteBucketById(this.tenant, "b-1");
    }

    @Test
    @DisplayName("a list is read to its last page; an object that cannot be removed is tried once")
    void everyPageIsReadAndTheLoopEnds() {
        List<Stream> all = new ArrayList<>(IntStream.range(0, 1201).mapToObj(i -> with(new Stream(), "st-" + i)).toList());
        Mockito.when(this.streams.findStreams(eq(this.tenant), any())).thenAnswer(call -> {
            Pageable page = call.getArgument(1);
            return Mono.defer(() -> Mono.just(new PageImpl<>(List.copyOf(all.subList(
                    Math.min((int) page.getOffset(), all.size()), Math.min((int) page.getOffset() + page.getPageSize(), all.size()))))));
        });
        List<String> tried = new ArrayList<>();
        Mockito.when(this.streams.deleteStreamById(eq(this.tenant), any())).thenAnswer(call -> Mono.defer(() -> {
            String id = call.getArgument(1);
            tried.add(id);
            if (id.equals("st-3")) {
                return Mono.error(new IllegalStateException("cluster unreachable"));
            }
            all.removeIf(s -> s.getId().equals(id));
            return Mono.empty();
        }));

        StepVerifier.create(purge().purge(this.tenant)).expectComplete().verify(Duration.ofSeconds(10));

        assertThat(tried).hasSize(1201).doesNotHaveDuplicates();
        assertThat(all).extracting(Stream::getId).containsExactly("st-3");
    }

    @Test
    @DisplayName("a locked project is unlocked, then removed with what it contains")
    void aLockedProjectDoesNotKeepTheOrganizationBehind() {
        this.project.setLocked(true);
        Mockito.when(this.projects.updateProject(eq(this.tenant), any(), any())).thenReturn(Mono.just(this.project));

        StepVerifier.create(purge().purge(this.tenant)).verifyComplete();

        InOrder order = Mockito.inOrder(this.projects);
        order.verify(this.projects).updateProject(this.tenant, this.project, this.project);
        order.verify(this.projects).deleteProjectById(this.tenant, "p-1");
        assertThat(this.project.isLocked()).isFalse();
    }

    /** Deletion methods the purge does not call, with what makes that right. */
    private static final Map<String, String> NOT_CALLED = Map.ofEntries(
            Map.entry("AgentAdminInputPort#deletePolicy", "rows only"),
            Map.entry("LlmAdminInputPort#deleteProvider", "rows only, sealed key included"),
            Map.entry("LlmAdminInputPort#deleteModel", "rows only"),
            Map.entry("LlmAdminInputPort#deleteBudget", "rows only"),
            Map.entry("RagInputPort#deleteIndex", "rows only: the text is in the database"),
            Map.entry("RagInputPort#deleteDocument", "rows only"),
            Map.entry("InvoiceManagerInputPort#deleteInvoiceByInvoiceId", "accounting, kept"),
            Map.entry("PaymentMethodManagerInputPort#deletePaymentMethodById", "accounting, kept"),
            Map.entry("PriceManagerInputPort#deletePriceByPriceId", "the platform's price list"),
            Map.entry("SubscriptionManagerInputPort#deleteSubscriptionById", "accounting, kept"),
            Map.entry("FirewallRuleManagerInputPort#deleteFirewallRuleById", "rows only"),
            Map.entry("ApplicationManagerInputPort#deleteApplicationById", "its client goes with the realm"),
            Map.entry("GroupManagerInputPort#deleteGroupById", "realm and rows, TenantDataPurge"),
            Map.entry("IdentityManagerInputPort#deleteIdentityById", "realm and rows, TenantDataPurge"),
            Map.entry("IdentityProviderManagerInputPort#deleteIdentityProviderById", "realm and rows, TenantDataPurge"),
            Map.entry("RoleManagerInputPort#deleteRoleById", "rows only"),
            Map.entry("RoleManagerInputPort#deleteRoleAssignment", "rows, TenantDataPurge"),
            Map.entry("ScimManagerInputPort#deleteConfiguration", "rows, TenantDataPurge"),
            Map.entry("ScimManagerInputPort#deleteUser", "rows, TenantDataPurge"),
            Map.entry("ScimManagerInputPort#deleteGroup", "rows, TenantDataPurge"),
            Map.entry("UserManagerInputPort#deleteUserById", "realm and rows, TenantDataPurge"),
            Map.entry("GlossaryManagerInputPort#deleteTerm", "rows only"),
            Map.entry("MetaManagerInputPort#deleteLayerByIdOrName", "rows only"),
            Map.entry("MetaManagerInputPort#deleteDatabaseByIdOrName", "rows only"),
            Map.entry("MetaManagerInputPort#deleteTableByIdOrName", "rows only"),
            Map.entry("MetaManagerInputPort#deleteFieldByIdOrName", "rows only"),
            Map.entry("TicketManagerInputPort#deleteTicketByTicketId", "rows only"),
            Map.entry("BridgeManagerInputPort#deleteBridgeById", "rows only"),
            Map.entry("BucketManagerInputPort#deleteFiles", "goes with the bucket"),
            Map.entry("DataManagerInputPort#deleteFiles", "files in the organization's own buckets"),
            Map.entry("DataStorePolicyInputPort#deleteForTenant", "rows only"),
            Map.entry("EnrollmentManagerInputPort#deleteEnrollmentById", "rows only"),
            Map.entry("ExperimentManagerInputPort#deleteExperimentRunById", "goes with its experiment"),
            Map.entry("GraphManagerInputPort#deleteGraphById", "rows only"),
            Map.entry("InfrastructureManagerInputPort#deleteInfrastructureById", "deletePrivateInfrastructuresOfTenant"),
            Map.entry("InstanceTypeManagerInputPort#deleteInstanceTypeById", "the platform's catalogue"),
            Map.entry("JobManagerInputPort#deleteRunByJobIdAndRunId", "goes with its job"),
            Map.entry("KerberosIdentityManagerInputPort#deleteIdentity", "internalPurgeTenantIdentities"),
            Map.entry("LibraryManagerInputPort#deleteLibraryById", "files in the organization's own bucket, which goes (or is reported) with it"),
            Map.entry("ManagedKdcManagerInputPort#deletePrincipal", "goes with the KDC"),
            Map.entry("ManagedKdcManagerInputPort#deleteTrust", "goes with the KDC"),
            Map.entry("ModelManagerInputPort#deleteVersionByModelId", "goes with its model"),
            Map.entry("QuotaManagerInputPort#deleteTenantQuota", "rows only"),
            Map.entry("RuntimeManagerInputPort#deleteVersionByRuntimeIdAndRuntimeVersionId", "goes with its runtime"),
            Map.entry("SecretStoreManagerInputPort#delete", "rows only: the values go with the secrets"),
            Map.entry("SessionManagerInputPort#deleteSession", "its pods go with its workspace, its rows with the others"),
            Map.entry("SocialManagerInputPort#deleteReaction", "rows only"),
            Map.entry("SocialManagerInputPort#deleteComment", "rows only"),
            Map.entry("TenantManagerInputPort#deleteLogo", "rows only"),
            Map.entry("TenantManagerInputPort#deleteTenant", "the deletion itself, for a sign-up that failed"),
            Map.entry("TenantManagerInputPort#deleteTenantByTenantId", "the deletion itself"),
            Map.entry("WorkflowManagerInputPort#deleteRunByWorkflowIdAndRunId", "goes with its workflow"));

    @Test
    @DisplayName("every deletion an input port offers is either called by the purge or listed here with a reason")
    void noDeletionIsForgotten() throws Exception {
        StepVerifier.create(purge().purge(this.tenant)).verifyComplete();
        Set<String> called = new TreeSet<>();
        for (Object mock : List.of(this.triggers, this.workflows, this.jobs, this.runtimes, this.endpoints, this.streams,
                this.workspaces, this.devices, this.dataStores, this.warehouses, this.models, this.experiments, this.buckets,
                this.connections, this.projects, this.secrets, this.infrastructures, this.kdcs, this.realms)) {
            String port = Mockito.mockingDetails(mock).getMockCreationSettings().getTypeToMock().getSimpleName();
            Mockito.mockingDetails(mock).getInvocations().forEach(i -> called.add(port + "#" + i.getMethod().getName()));
        }

        Set<String> offered = new TreeSet<>();
        for (var resource : new PathMatchingResourcePatternResolver().getResources("classpath*:graal/systems/*/port/*InputPort.class")) {
            String path = resource.getURL().toString();
            String name = path.substring(path.lastIndexOf("graal/systems/"), path.length() - ".class".length()).replace('/', '.');
            Class<?> port = Class.forName(name);
            Arrays.stream(port.getMethods())
                    .filter(m -> m.getName().startsWith("delete"))
                    .forEach(m -> offered.add(port.getSimpleName() + "#" + m.getName()));
        }

        assertThat(offered).as("the scan finds the ports").contains("DataStoreManagerInputPort#deleteDataStore");
        assertThat(offered.stream().filter(m -> !called.contains(m) && !NOT_CALLED.containsKey(m)).toList())
                .as("call it from TenantResourcePurge, or say in NOT_CALLED why nothing is left behind").isEmpty();
        assertThat(NOT_CALLED.keySet().stream().filter(m -> !offered.contains(m) || called.contains(m)).toList())
                .as("stale entries").isEmpty();
    }

    @Test
    @DisplayName("everything goes, in order: workflows, jobs, warehouses PURGED (volumes included), connections, projects, declared Kerberos realms (never the projection of the managed KDC), managed KDC, secrets, private infrastructures")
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
        // Security review of #941, no. 3: ALL the tenant's identities, right before its realms.
        order.verify(this.realms).internalPurgeTenantIdentities(this.tenant);
        order.verify(this.realms).deleteRealm(this.tenant, "r-1");
        order.verify(this.kdcs).deleteKdc(this.tenant);
        Mockito.verify(this.realms, Mockito.never()).deleteRealm(this.tenant, "kdc-1");
        order.verify(this.secrets).deleteSecretById(this.tenant, "s-1");
        order.verify(this.infrastructures).deletePrivateInfrastructuresOfTenant(this.tenant);
    }

    @Test
    @DisplayName("an object that refuses (locked project, unreachable warehouse) does not stop the others")
    void aFailureIsIsolated() {
        Mockito.when(this.workflows.deleteWorkflowById(this.tenant, "w-1")).thenReturn(Mono.error(new IllegalStateException("refusal")));
        Mockito.when(this.warehouses.findDataWarehouses(eq(this.tenant), any())).thenReturn(Mono.error(new IllegalStateException("base")));
        Mockito.when(this.projects.deleteProjectById(this.tenant, "p-1")).thenReturn(Mono.error(new IllegalStateException("PROJECT_LOCKED")));
        Mockito.when(this.kdcs.deleteKdc(this.tenant)).thenReturn(Mono.error(new IllegalStateException("cluster unreachable")));
        Mockito.when(this.realms.internalPurgeTenantIdentities(this.tenant)).thenReturn(Mono.error(new IllegalStateException("base")));

        StepVerifier.create(purge().purge(this.tenant)).verifyComplete();

        Mockito.verify(this.workflows).deleteWorkflowById(this.tenant, "w-2");
        Mockito.verify(this.jobs).deleteJobByJobId(this.tenant, "j-1");
        Mockito.verify(this.secrets).deleteSecretById(this.tenant, "s-1");
        Mockito.verify(this.infrastructures).deletePrivateInfrastructuresOfTenant(this.tenant);
        Mockito.verify(this.realms).deleteRealm(this.tenant, "r-1");
    }

    @Test
    @DisplayName("system context disabled (no port): the purge completes without doing anything")
    @SuppressWarnings("unchecked")
    void withoutPortsItCompletes() {
        ObjectProvider<Object> none = Mockito.mock(ObjectProvider.class);
        TenantResourcePurge purge = new TenantResourcePurge((ObjectProvider) none, (ObjectProvider) none, (ObjectProvider) none,
                (ObjectProvider) none, (ObjectProvider) none, (ObjectProvider) none, (ObjectProvider) none, (ObjectProvider) none,
                (ObjectProvider) none, (ObjectProvider) none, (ObjectProvider) none, (ObjectProvider) none, (ObjectProvider) none,
                (ObjectProvider) none, (ObjectProvider) none, (ObjectProvider) none, (ObjectProvider) none, (ObjectProvider) none,
                (ObjectProvider) none, (ObjectProvider) none);

        StepVerifier.create(purge.purge(this.tenant)).verifyComplete();
    }

    @Test
    @DisplayName("the lake goes once nothing writes to it any more, and before the projects")
    void lakeAfterTheWritersAndBeforeTheProjects() {
        StepVerifier.create(purge().purge(this.tenant)).verifyComplete();

        InOrder order = Mockito.inOrder(this.jobs, this.streams, this.workspaces, this.warehouses, this.lake, this.projects);
        order.verify(this.jobs).deleteJobByJobId(this.tenant, "j-1");
        order.verify(this.streams).deleteStreamById(this.tenant, "st-1");
        order.verify(this.workspaces).deleteWorkspaceById(this.tenant, "ws-1");
        order.verify(this.warehouses).deleteDataWarehouseById(eq(this.tenant), eq("dw-1"), Mockito.anyBoolean());
        order.verify(this.lake).forgetTenantLake(this.tenant);
        order.verify(this.projects).deleteProjectById(this.tenant, "p-1");
    }

    @Test
    @DisplayName("a lake that cannot be removed does not stop the rest of the deletion")
    void lakeFailureDoesNotStopTheRest() {
        Mockito.when(this.lake.forgetTenantLake(this.tenant)).thenReturn(Mono.error(new IllegalStateException("boom")));

        StepVerifier.create(purge().purge(this.tenant)).verifyComplete();

        Mockito.verify(this.projects).deleteProjectById(this.tenant, "p-1");
        Mockito.verify(this.secrets).deleteSecretById(this.tenant, "s-1");
    }

}
