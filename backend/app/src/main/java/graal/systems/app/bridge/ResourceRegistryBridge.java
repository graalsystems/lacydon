package graal.systems.app.bridge;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.FeatureDisabledException;
import graal.systems.core.SharedErrorCodes;
import graal.systems.core.Tenant;
import graal.systems.iam.adapter.LocalApplicationRepositoryAdapter;
import graal.systems.iam.adapter.LocalGroupRepositoryAdapter;
import graal.systems.iam.adapter.LocalIdentityRepositoryAdapter;
import graal.systems.iam.adapter.LocalUserRepositoryAdapter;
import graal.systems.iam.adapter.ResourceRegistryAdapter;
import graal.systems.meta.adapter.LayerRepositoryAdapter;
import graal.systems.security.rbac.CommonActions;
import graal.systems.system.Workspace;
import graal.systems.system.Experiment;
import graal.systems.system.Workflow;
import graal.systems.system.Job;
import graal.systems.system.adapter.BridgeRepositoryAdapter;
import graal.systems.system.adapter.BucketRepositoryAdapter;
import graal.systems.system.adapter.DataStoreRepositoryAdapter;
import graal.systems.system.adapter.DataWarehouseRepositoryAdapter;
import graal.systems.system.adapter.DeviceRepositoryAdapter;
import graal.systems.system.adapter.EndpointRepositoryAdapter;
import graal.systems.system.adapter.EnrollmentRepositoryAdapter;
import graal.systems.system.adapter.ExperimentRepositoryAdapter;
import graal.systems.system.adapter.InfrastructureRepositoryAdapter;
import graal.systems.system.adapter.JobRepositoryAdapter;
import graal.systems.system.adapter.ProjectRepositoryAdapter;
import graal.systems.system.adapter.SecretRepositoryAdapter;
import graal.systems.system.adapter.StreamRepositoryAdapter;
import graal.systems.system.adapter.WorkflowRepositoryAdapter;
import graal.systems.system.adapter.WorkspaceRepositoryAdapter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;
import java.util.function.BiFunction;
import java.util.function.Function;

/**
 * The existence of a resource for {@code POST /assignments} ({@link ResourceRegistryAdapter}, 2026-10-06).
 * One type per resource that RBAC evaluates ({@code doIfPermission}/{@code hasPermission} on this type);
 * the resource is read in its context's repository, bounded to the tenant, without a permission check (the
 * right to share is checked beforehand, by {@code RoleManager}).
 *
 * <p>A catalog resource is a layer, a database or a table (ADR 0131): the only type with ancestors.</p>
 *
 * <p>The repositories are resolved at call time ({@link ObjectProvider}): a context switched off by its flag
 * does not bring startup down, and an assignment on one of its resources answers 501
 * {@code feature_disabled} (rule 2).</p>
 */
@Service
public class ResourceRegistryBridge implements ResourceRegistryAdapter {

    private final Map<String, BiFunction<Tenant, String, Mono<?>>> finders = new LinkedHashMap<>();
    private final Map<String, BiFunction<Tenant, String, Mono<String>>> projectFinders = new LinkedHashMap<>();
    private final ObjectProvider<LayerRepositoryAdapter> layers;

    public ResourceRegistryBridge(ObjectProvider<ProjectRepositoryAdapter> projects,
                                  ObjectProvider<JobRepositoryAdapter> jobs,
                                  ObjectProvider<WorkflowRepositoryAdapter> workflows,
                                  ObjectProvider<ExperimentRepositoryAdapter> experiments,
                                  ObjectProvider<BucketRepositoryAdapter> buckets,
                                  ObjectProvider<SecretRepositoryAdapter> secrets,
                                  ObjectProvider<InfrastructureRepositoryAdapter> infrastructures,
                                  ObjectProvider<WorkspaceRepositoryAdapter> workspaces,
                                  ObjectProvider<DataWarehouseRepositoryAdapter> dataWarehouses,
                                  ObjectProvider<StreamRepositoryAdapter> streams,
                                  ObjectProvider<EndpointRepositoryAdapter> endpoints,
                                  ObjectProvider<DeviceRepositoryAdapter> devices,
                                  ObjectProvider<EnrollmentRepositoryAdapter> enrollments,
                                  ObjectProvider<BridgeRepositoryAdapter> bridges,
                                  ObjectProvider<LayerRepositoryAdapter> layers,
                                  ObjectProvider<LocalIdentityRepositoryAdapter> identities,
                                  ObjectProvider<LocalGroupRepositoryAdapter> groups,
                                  ObjectProvider<LocalUserRepositoryAdapter> users,
                                  ObjectProvider<LocalApplicationRepositoryAdapter> applications,
                                  ObjectProvider<DataStoreRepositoryAdapter> dataStores) {
        // The tenant itself: an assignment on ANOTHER tenant would never be used (RBAC reads
        // the assignments under the tenant of the request).
        this.finders.put(CommonActions.TENANT, (tenant, id) -> Objects.equals(tenant.getId(), id) ? Mono.just(tenant) : Mono.empty());
        put(CommonActions.PROJECT, projects, (a, t, id) -> a.findProjectById(t, id));
        contained(CommonActions.JOB, jobs, (a, t, id) -> a.findJobByJobId(t, id), Job::getProjectId);
        contained(CommonActions.WORKFLOW, workflows, (a, t, id) -> a.findWorkflowById(t, id), Workflow::getProjectId);
        contained(CommonActions.EXPERIMENT, experiments, (a, t, id) -> a.findExperimentById(t, id), Experiment::getProjectId);
        put(CommonActions.BUCKET, buckets, (a, t, id) -> a.findBucketByBucketId(t, id));
        put(CommonActions.SECRET, secrets, (a, t, id) -> a.findSecretById(t, id));
        put(CommonActions.INFRASTRUCTURE, infrastructures, (a, t, id) -> a.findInfrastructureById(t, id));
        contained(CommonActions.WORKSPACE, workspaces, (a, t, id) -> a.findWorkspaceById(t, id), Workspace::getProjectId);
        put(CommonActions.DATAWAREHOUSE, dataWarehouses, (a, t, id) -> a.findDataWarehouseById(t, id));
        // Managed data stores (ADR 0120): RBAC evaluates /datastore/* on the store (DataStoreManager, low-code bindings).
        put(CommonActions.DATASTORE, dataStores, (a, t, id) -> a.findDataStoreById(t, id));
        put(CommonActions.STREAM, streams, (a, t, id) -> a.findStreamById(t, id));
        put(CommonActions.ENDPOINT, endpoints, (a, t, id) -> a.findEndpointById(t, id));
        inProject(CommonActions.ENDPOINT, endpoints, (a, t, id) -> a.findProjectIdOfEndpoint(t, id));
        put(CommonActions.DEVICE, devices, (a, t, id) -> a.findDeviceById(t, id));
        put(CommonActions.ENROLLMENT, enrollments, (a, t, id) -> a.findEnrollmentById(t, id));
        put(CommonActions.BRIDGE, bridges, (a, t, id) -> a.findBridgeById(t, id));
        // A layer, a database or a table, designated by its id (MetaManager: CATALOG on the id).
        this.layers = layers;
        put(CommonActions.CATALOG, layers, (a, t, id) -> a.findCatalogAncestors(t, id));
        put(CommonActions.IDENTITY, identities, (a, t, id) -> a.findIdentityById(t, id));
        put(CommonActions.GROUP, groups, (a, t, id) -> a.findGroupById(t, id));
        put(CommonActions.USER, users, (a, t, id) -> a.findUserById(t, id));
        put(CommonActions.APPLICATION, applications, (a, t, id) -> a.findApplicationById(t, id));
    }

    @FunctionalInterface
    private interface Finder<A> {
        Mono<?> find(A adapter, Tenant tenant, String id);
    }

    private <A> void put(String type, ObjectProvider<A> provider, Finder<A> finder) {
        this.finders.put(type, (tenant, id) -> {
            A adapter = provider.getIfAvailable();
            if (adapter == null) {
                return Mono.error(new FeatureDisabledException("assignment-resource/" + type));
            }
            return finder.find(adapter, tenant, id);
        });
    }

    @FunctionalInterface
    private interface Reader<A, R> {
        Mono<R> find(A adapter, Tenant tenant, String id);
    }

    /** A type whose resources belong to a project: found as the others, and asked for that project. */
    private <A, R> void contained(String type, ObjectProvider<A> provider, Reader<A, R> reader,
                                  Function<R, String> project) {
        put(type, provider, reader::find);
        inProject(type, provider, (a, t, id) -> reader.find(a, t, id).mapNotNull(project));
    }

    private <A> void inProject(String type, ObjectProvider<A> provider, Reader<A, String> project) {
        // The context switched off: nothing to inherit.
        this.projectFinders.put(type, (tenant, id) -> Mono.justOrEmpty(provider.getIfAvailable())
                .flatMap(a -> project.find(a, tenant, id)));
    }

    @Override
    public Mono<String> projectOf(Tenant tenant, String resourceType, String resourceId) {
        BiFunction<Tenant, String, Mono<String>> finder = this.projectFinders.get(resourceType);
        return finder == null ? Mono.empty() : Mono.defer(() -> finder.apply(tenant, resourceId));
    }

    /** The accepted types, sorted (the error message and the tests name them). */
    public java.util.SortedSet<String> types() {
        return new TreeSet<>(this.finders.keySet());
    }

    @Override
    public Flux<String> ancestors(Tenant tenant, String resourceType, String resourceId) {
        if (!CommonActions.CATALOG.equals(resourceType)) {
            return Flux.empty();
        }
        // The context switched off: nothing to inherit; exists() answers 501 for the write itself.
        return Mono.justOrEmpty(this.layers.getIfAvailable())
                .flatMap(a -> a.findCatalogAncestors(tenant, resourceId))
                .flatMapIterable(ids -> ids);
    }

    @Override
    public Mono<Boolean> exists(Tenant tenant, String resourceType, String resourceId) {
        BiFunction<Tenant, String, Mono<?>> finder = this.finders.get(resourceType);
        if (finder == null) {
            return Mono.error(SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException(
                    "resource_type", "one of " + String.join(", ", types()), String.valueOf(resourceType)));
        }
        return Mono.defer(() -> finder.apply(tenant, resourceId)).hasElement();
    }
}
