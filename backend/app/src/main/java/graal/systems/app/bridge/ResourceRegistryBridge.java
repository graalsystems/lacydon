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
import reactor.core.publisher.Mono;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;
import java.util.function.BiFunction;

/**
 * L'existence d'une ressource pour {@code POST /assignments} ({@link ResourceRegistryAdapter}, 2026-10-06).
 * Un type par ressource que le RBAC évalue ({@code doIfPermission}/{@code hasPermission} sur ce type) ;
 * la ressource est lue dans le dépôt de son contexte, borné au locataire, sans contrôle de droit (le droit
 * de partager est vérifié avant, par {@code RoleManager}).
 *
 * <p>Les dépôts sont résolus à l'appel ({@link ObjectProvider}) : un contexte coupé par son drapeau ne
 * fait pas tomber le démarrage, et une affectation sur l'une de ses ressources répond 501
 * {@code feature_disabled} (règle 2).</p>
 */
@Service
public class ResourceRegistryBridge implements ResourceRegistryAdapter {

    private final Map<String, BiFunction<Tenant, String, Mono<?>>> finders = new LinkedHashMap<>();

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
        // Le locataire lui-même : une affectation sur un AUTRE locataire ne servirait jamais (le RBAC lit
        // les affectations sous le locataire de la requête).
        this.finders.put(CommonActions.TENANT, (tenant, id) -> Objects.equals(tenant.getId(), id) ? Mono.just(tenant) : Mono.empty());
        put(CommonActions.PROJECT, projects, (a, t, id) -> a.findProjectById(t, id));
        put(CommonActions.JOB, jobs, (a, t, id) -> a.findJobByJobId(t, id));
        put(CommonActions.WORKFLOW, workflows, (a, t, id) -> a.findWorkflowById(t, id));
        put(CommonActions.EXPERIMENT, experiments, (a, t, id) -> a.findExperimentById(t, id));
        put(CommonActions.BUCKET, buckets, (a, t, id) -> a.findBucketByBucketId(t, id));
        put(CommonActions.SECRET, secrets, (a, t, id) -> a.findSecretById(t, id));
        put(CommonActions.INFRASTRUCTURE, infrastructures, (a, t, id) -> a.findInfrastructureById(t, id));
        put(CommonActions.WORKSPACE, workspaces, (a, t, id) -> a.findWorkspaceById(t, id));
        put(CommonActions.DATAWAREHOUSE, dataWarehouses, (a, t, id) -> a.findDataWarehouseById(t, id));
        // Magasins gérés (ADR 0120) : le RBAC évalue /datastore/* sur le magasin (DataStoreManager, liaisons du low-code).
        put(CommonActions.DATASTORE, dataStores, (a, t, id) -> a.findDataStoreById(t, id));
        put(CommonActions.STREAM, streams, (a, t, id) -> a.findStreamById(t, id));
        put(CommonActions.ENDPOINT, endpoints, (a, t, id) -> a.findEndpointById(t, id));
        put(CommonActions.DEVICE, devices, (a, t, id) -> a.findDeviceById(t, id));
        put(CommonActions.ENROLLMENT, enrollments, (a, t, id) -> a.findEnrollmentById(t, id));
        put(CommonActions.BRIDGE, bridges, (a, t, id) -> a.findBridgeById(t, id));
        // Une couche du catalogue se désigne par son id (MetaManager : CATALOG sur layer.getId()) ; le dépôt
        // cherche aussi par nom, d'où la comparaison.
        put(CommonActions.CATALOG, layers, (a, t, id) -> a.findLayerByIdOrName(t, id).filter(l -> id.equals(l.getId())));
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

    /** Les types acceptés, triés (le message d'erreur et les tests les nomment). */
    public java.util.SortedSet<String> types() {
        return new TreeSet<>(this.finders.keySet());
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
