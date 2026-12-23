package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.AuthenticationType;
import graal.systems.core.FeatureDisabledException;
import graal.systems.core.InternalAuthentication;
import graal.systems.core.Quotas;
import graal.systems.core.Secret;
import graal.systems.core.SystemAuthentications;
import graal.systems.core.Tenant;
import graal.systems.core.date.InstantFactory;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.CommonRoles;
import graal.systems.security.rbac.RbacService;
import graal.systems.system.DataStore;
import graal.systems.system.DataStoreCredentials;
import graal.systems.system.DataStoreEngines;
import graal.systems.system.EcphoriaDataStoreOptions;
import graal.systems.system.DataStoreInspection;
import graal.systems.system.DataStoreReplication;
import graal.systems.system.HeldSecrets;
import graal.systems.system.LowCodeCredentials;
import graal.systems.system.ManagedResource;
import graal.systems.system.Neo4jDataStoreOptions;
import graal.systems.system.PagedLogs;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.adapter.DataStoreEngine;
import graal.systems.system.adapter.DataStoreRepositoryAdapter;
import graal.systems.system.adapter.DataStoreSchedulerAdapter;
import graal.systems.system.port.DataStoreManagerInputPort;
import graal.systems.system.port.DataStorePolicyInputPort;
import graal.systems.system.port.ManagedConnectionsInputPort;
import graal.systems.system.port.QuotaManagerInputPort;
import graal.systems.system.port.SecretManagerInputPort;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * The non-SQL MANAGED data stores ({@code /datastores}, ADR 0120): Neo4j, Milvus, Qdrant, OpenSearch,
 * alongside the warehouses (whose code does not move).
 *
 * <ul>
 *   <li><b>Permissions</b> (ADR 0096): {@code /datastore/create} on the TENANT (a data store is always
 *   managed: it
 *       consumes the infrastructure's compute), {@code /project/edit} to attach it; read, modify, delete on
 *       the data store; the creator becomes its Data Store Owner. The permission is checked BEFORE any
 *       validation of the body.</li>
 *   <li><b>Policy</b> (§3, D4): engine switched off or without implementation → 501
 *   {@code datastore.<engine>};
 *       Neo4j Enterprise without an attested license → 501 {@code datastore.neo4j-enterprise}; replication
 *       out of bounds → 400 {@code DATASTORE_INVALID} naming the field.</li>
 *   <li><b>Creation order</b>: everything that can refuse (policy, {@code datastores.max} quota, location,
 *       instance type, storage, resource quotas) BEFORE the vault, the row and the cluster; then the
 *       secrets, ALL HELD (read-only, write, administration; review of 2026-11-14: {@code /secret/read}
 *       opens none of them), the row, the deployment. Single-account engine (Neo4j Community): no read
 *       secret. If the cluster refuses, neither the row nor the secrets remain.</li>
 *   <li><b>Scale</b>: a PATCH of {@code replication.replicas} counts as scaling; scaling up passes the quota
 *   on
 *       the difference; scaling DOWN answers 501 {@code datastore.scale-down} as long as the runtime flag
 *       {@code graal.datastore.scale-down.enabled} is false (ADR 0107), 501
 *       {@code datastore.<engine>.scale-down} for an engine that cannot remove a member (Milvus, Neo4j
 *       Community); otherwise one step at a time, data store running: engine-specific draining, StatefulSet
 *       − 1, volume of the removed ordinal deleted, member forgotten (lot 9).</li>
 * </ul>
 */
@Slf4j
@Service
public class DataStoreManager implements DataStoreManagerInputPort {

    /** The feature named by the 501 of a scale-down as long as it is not proven (ADR 0120 §3, lot 9). */
    public static final String SCALE_DOWN_FEATURE = "datastore.scale-down";
    /** Neo4j Enterprise without an attested license for the tenant (ADR 0120, D3). */
    public static final String NEO4J_ENTERPRISE_FEATURE = "datastore.neo4j-enterprise";

    private final DataStoreRepositoryAdapter repository;
    private final DataStorePolicyInputPort policies;
    private final DataStoreEngineRegistry engines;
    private final RbacService rbacService;
    private final QuotaManagerInputPort quotaManagerInputPort;
    private final SecretManagerInputPort secretManagerInputPort;
    private final InstantFactory instantFactory;
    private final DataStoreQuotaGuard quotaGuard;
    private final ObjectProvider<ManagedConnectionsInputPort> managedConnections;

    /** The deployment; absent when the Kubernetes scheduler is switched off (every data store then answers 501). */
    private DataStoreSchedulerAdapter scheduler;

    @Setter
    @Value("${graal.datastore.scale-down.enabled:false}")
    private boolean scaleDownEnabled;

    /** Lot 9: the bounded wait for a member's draining, then for its pod to be gone. */
    @Setter
    @Value("${graal.datastore.scale-down.timeout:PT10M}")
    private Duration scaleDownTimeout = Duration.ofMinutes(10);

    @Setter
    @Value("${keycloak.issuers:}")
    private String issuerOrigin;

    /**
     * The state of a data store of the list: beyond it, {@code unknown} (a slow infrastructure does not block the
     * list).
     */
    @Setter
    @Value("${graal.datastore.list.status-timeout-ms:3000}")
    private long listStatusTimeoutMs = 3000;

    @Autowired
    public DataStoreManager(DataStoreRepositoryAdapter repository, DataStorePolicyInputPort policies, DataStoreEngineRegistry engines,
                            RbacService rbacService, QuotaManagerInputPort quotaManagerInputPort, SecretManagerInputPort secretManagerInputPort,
                            InstantFactory instantFactory, DataStoreQuotaGuard quotaGuard,
                            ObjectProvider<ManagedConnectionsInputPort> managedConnections) {
        this.repository = repository;
        this.policies = policies;
        this.engines = engines;
        this.rbacService = rbacService;
        this.quotaManagerInputPort = quotaManagerInputPort;
        this.secretManagerInputPort = secretManagerInputPort;
        this.instantFactory = instantFactory;
        this.quotaGuard = quotaGuard;
        this.managedConnections = managedConnections;
    }

    @Autowired(required = false)
    public void setScheduler(DataStoreSchedulerAdapter scheduler) {
        this.scheduler = scheduler;
    }

    // ── Read ─────────────────────────────────────────────────────────────────────────────────

    @Override
    public Mono<Page<DataStore>> findDataStores(Tenant tenant, Pageable pageable) {
        return this.repository.findDataStores(tenant)
                .filterWhen(d -> this.rbacService.hasPermission(tenant, d, CommonActions.DATASTORE_READ))
                .collectList()
                .flatMap(all -> {
                    int from = (int) Math.min(all.size(), pageable.isPaged() ? pageable.getOffset() : 0);
                    int to = pageable.isPaged() ? Math.min(all.size(), from + pageable.getPageSize()) : all.size();
                    return Flux.fromIterable(all.subList(from, to))
                            .flatMapSequential(d -> withStatus(tenant, d)
                                    .timeout(Duration.ofMillis(this.listStatusTimeoutMs))
                                    .onErrorResume(e -> {
                                        d.setStatus(DataStore.UNKNOWN);
                                        return Mono.just(d);
                                    }), 4)
                            .collectList()
                            .map(content -> (Page<DataStore>) new PageImpl<>(content, pageable, all.size()));
                });
    }

    @Override
    public Mono<DataStore> findDataStoreById(Tenant tenant, String id) {
        return this.rbacService.doIfPermission(tenant, CommonActions.DATASTORE, id, CommonActions.DATASTORE_READ,
                this.repository.findDataStoreById(tenant, id).flatMap(d -> withStatus(tenant, d)));
    }

    /** The state read in the cluster and what the engine sets on its options; {@code unknown} if nothing answers. */
    Mono<DataStore> withStatus(Tenant tenant, DataStore dataStore) {
        decorate(dataStore);
        if (this.scheduler == null) {
            dataStore.setStatus(DataStore.UNKNOWN);
            return Mono.just(dataStore);
        }
        return Mono.defer(() -> this.scheduler.findStatus(tenant, dataStore))
                .onErrorResume(e -> {
                    log.debug("Data store {}: unreadable state ({})", dataStore.getId(), e.getClass().getSimpleName());
                    return Mono.just(DataStore.UNKNOWN);
                })
                .defaultIfEmpty(DataStore.UNKNOWN)
                .map(status -> {
                    dataStore.setStatus(dataStore.isStopped() && DataStore.UNKNOWN.equals(status) ? DataStore.STOPPED : status);
                    return dataStore;
                });
    }

    private void decorate(DataStore dataStore) {
        dataStore.setFamily(DataStoreEngines.family(dataStore.getEngine()));
        this.engines.find(dataStore.getEngine()).ifPresent(e -> e.decorate(dataStore));
    }

    // ── Creation ────────────────────────────────────────────────────────────────────────────────

    /**
     * {@code @Transactional}: resource quotas are checked under the tenant lock ({@link DataStoreQuotaGuard}),
     * held until the commit of the row that makes the data store count.
     */
    @Override
    @Transactional
    public Mono<DataStore> createDataStore(Tenant tenant, DataStore dataStore) {
        return Mono.defer(() -> {
            String project = projectOf(dataStore);
            dataStore.setProjectId(project);
            dataStore.setLabels(withProject(dataStore.getLabels(), project));
            return ReactiveSecurityContextHolder.getContext()
                    .map(SecurityContext::getAuthentication)
                    .flatMap(a -> DataResourceRights.doIfCanCreate(this.rbacService, tenant, CommonActions.DATASTORE_CREATE, true,
                                    dataStore.getLabels(), Mono.defer(() -> create(tenant, dataStore, (InternalAuthentication) a)))
                            .flatMap(created -> assignOwner(tenant, created, (InternalAuthentication) a)));
        });
    }

    @Override
    public Mono<Void> requireDataStoreCreate(Tenant tenant) {
        return this.rbacService.doIfPermission(tenant, CommonActions.TENANT, tenant.getId(), CommonActions.DATASTORE_CREATE, Mono.<Void>empty());
    }

    @Override
    public Mono<Void> requireDataStoreEdit(Tenant tenant, String id) {
        return this.rbacService.doIfPermission(tenant, CommonActions.DATASTORE, id, CommonActions.DATASTORE_EDIT, Mono.<Void>empty());
    }

    private Mono<DataStore> create(Tenant tenant, DataStore dataStore, InternalAuthentication authentication) {
        String engineId = DataStoreEngines.normalise(dataStore.getEngine());
        if (engineId == null) {
            return Mono.error(DataStorePolicies.invalid("engine is required, one of " + DataStoreEngines.ENGINES));
        }
        if (!DataStoreEngines.known(engineId)) {
            return Mono.error(DataStorePolicies.invalid("engine must be one of " + DataStoreEngines.ENGINES));
        }
        dataStore.setEngine(engineId);
        if (StringUtils.isBlank(dataStore.getName()) || dataStore.getName().length() > 255) {
            return Mono.error(DataStorePolicies.invalid("name is required (255 characters at most)"));
        }
        dataStore.setName(dataStore.getName().strip());
        if (dataStore.getOptions() == null) {
            dataStore.setOptions(DataStoreEngines.emptyOptions(engineId));
        } else if (!engineId.equals(dataStore.getOptions().engine())) {
            return Mono.error(DataStorePolicies.invalid("options.engine must be the engine of the data store (" + engineId + ")"));
        }
        if (dataStore.getOptions() instanceof graal.systems.system.EcphoriaDataStoreOptions ecphoria) {
            // Role, fingerprint, names, namespace, labels: refused here, with an explicit 400, before any vault and cluster.
            try {
                ecphoria.validate();
            } catch (RuntimeException e) {
                return Mono.error(e);
            }
        }
        // What only the server sets: erased, whatever the body.
        clearServerFields(dataStore);
        if (AuthenticationType.USER.equals(authentication.getType())) {
            dataStore.setOwner(authentication.getUser().getId());
        } else if (StringUtils.isBlank(dataStore.getOwner())) {
            return Mono.error(StandardErrorCodes.MISSING_OWNER.wrapAsException());
        }
        String edition = DataStoreEngines.edition(dataStore);
        return this.policies.effective(tenant, engineId).flatMap(policy -> {
            if (Boolean.FALSE.equals(policy.getEnabled())) {
                return Mono.<DataStore>error(new FeatureDisabledException("datastore." + engineId));
            }
            if (Neo4jDataStoreOptions.ENTERPRISE.equals(edition) && !policy.licenceAttested()) {
                return Mono.<DataStore>error(new FeatureDisabledException(NEO4J_ENTERPRISE_FEATURE));
            }
            DataStorePolicies.validateRequest(dataStore, policy, edition);
            if (dataStore.getOptions() instanceof Neo4jDataStoreOptions o) {
                o.setEdition(edition);
            }
            DataStoreEngine engine = this.engines.require(engineId);
            String feature = engine.unavailableFeature(dataStore);
            if (feature != null) {
                return Mono.<DataStore>error(new FeatureDisabledException(feature));
            }
            if (this.scheduler == null) {
                return Mono.<DataStore>error(new FeatureDisabledException("datastore." + engineId));
            }
            return this.quotaManagerInputPort.canUpdateQuota(tenant, Quotas.DATASTORES_MAX, 1).flatMap(quota -> {
                if (!quota.getT1()) {
                    return Mono.<DataStore>error(StandardErrorCodes.QUOTA_EXCEEDED.wrapAsException("dataStores", quota.getT2(), quota.getT3(), quota.getT4()));
                }
                Instant now = this.instantFactory.now();
                dataStore.setId(UUID.randomUUID().toString());
                dataStore.setCreated(now);
                dataStore.setUpdated(now);
                return deploy(tenant, dataStore, engine);
            });
        });
    }

    /** The location and instance type, then the resource quotas, then the vault, the row and the cluster. */
    private Mono<DataStore> deploy(Tenant tenant, DataStore dataStore, DataStoreEngine engine) {
        DataStoreCredentials credentials = engine.newCredentials(dataStore);
        // Review of 2026-11-14: a SINGLE-account engine (Neo4j Community) has no read secret — its only
        // account is the superuser, HELD under the write label and handed out under /datastore/edit only.
        boolean single = engine.singleAccount(dataStore);
        return this.scheduler.prepare(tenant, dataStore)
                // ADR 0120 §3: each replica counts in runs.cpu.max / runs.memory.max, refused BEFORE the vault.
                .then(Mono.defer(() -> this.quotaGuard.admit(tenant, dataStore)))
                .then(Mono.defer(() -> single ? Mono.just(Optional.<Secret>empty())
                        : seal(tenant, readSecret(dataStore, credentials.read())).map(Optional::of)))
                .map(read -> read.map(Secret::getId).orElse(""))
                .flatMap(readSecretId -> Mono.defer(() -> seal(tenant, writeSecret(dataStore, credentials.write())))
                        .onErrorResume(e -> dropSecrets(tenant, dataStore, readSecretId, null).then(Mono.<Secret>error(e)))
                        // The administration account (OpenSearch, Neo4j Enterprise, Milvus), HELD too; absent: none.
                        .flatMap(write -> (StringUtils.isBlank(credentials.admin()) ? Mono.just(Optional.<Secret>empty())
                                : Mono.defer(() -> seal(tenant, adminSecret(dataStore, credentials.admin()))).map(Optional::of))
                                .onErrorResume(e -> dropSecrets(tenant, dataStore, readSecretId, write.getId()).then(Mono.<Optional<Secret>>error(e)))
                                .map(admin -> new String[]{write.getId(), admin.map(Secret::getId).orElse(null)}))
                        .flatMap(held -> {
                            String readId = StringUtils.trimToNull(readSecretId);
                            String writeId = held[0];
                            String adminId = held[1];
                            dataStore.setReadSecretId(readId);
                            dataStore.setWriteSecretId(writeId);
                            dataStore.setAdminSecretId(adminId);
                            return this.repository.createDataStore(tenant, dataStore)
                                    .flatMap(row -> this.scheduler.create(tenant, dataStore, credentials)
                                            // The cluster refused: neither the row nor the secrets remain.
                                            .onErrorResume(e -> this.repository.deleteDataStore(tenant, dataStore.getId())
                                                    .onErrorResume(cleanup -> {
                                                        log.error("Data store {}: row not removed after the deployment failure", dataStore.getId(), cleanup);
                                                        return Mono.empty();
                                                    })
                                                    .then(Mono.defer(() -> dropSecrets(tenant, dataStore, readId, writeId, adminId)))
                                                    .then(Mono.<DataStore>error(e))))
                                    // Certificate (public) and addresses set by the deployment: in the row.
                                    .flatMap(deployed -> this.repository.updateDataStore(tenant, dataStore)
                                            .flatMap(d -> this.quotaManagerInputPort.incrementOrDecrementValueForQuota(tenant, Quotas.DATASTORES_MAX, 1)
                                                    .thenReturn(d))
                                            // A step AFTER the deployment fails: the transaction cancels the row, the
                                            // cluster and the vault would keep nothing to find them again.
                                            .onErrorResume(e -> undoDeployed(tenant, dataStore, readId, writeId, adminId).then(Mono.<DataStore>error(e))));
                        }))
                .map(d -> {
                    decorate(d);
                    d.setStatus(DataStore.STARTING);
                    return d;
                });
    }

    private Mono<DataStore> assignOwner(Tenant tenant, DataStore dataStore, InternalAuthentication authentication) {
        if (AuthenticationType.USER.equals(authentication.getType())) {
            return this.rbacService.assignForCurrentUser(tenant, CommonRoles.DATASTORE_OWNER, CommonActions.DATASTORE, dataStore.getId())
                    .thenReturn(dataStore);
        }
        return this.rbacService.assign(tenant, CommonRoles.DATASTORE_OWNER, authentication.getType().toString().toLowerCase(Locale.ROOT),
                dataStore.getOwner(), CommonActions.DATASTORE, dataStore.getId()).thenReturn(dataStore);
    }

    static void clearServerFields(DataStore dataStore) {
        dataStore.setFamily(DataStoreEngines.family(dataStore.getEngine()));
        dataStore.setVersion(null);
        dataStore.setStatus(null);
        dataStore.setEndpoints(new ArrayList<>());
        dataStore.setTlsCertificate(null);
        dataStore.setConnectionId(null);
        dataStore.setStopped(false);
        dataStore.setReadSecretId(null);
        dataStore.setWriteSecretId(null);
        dataStore.setAdminSecretId(null);
    }

    /** The attachment project: {@code project_id}, otherwise the label {@code graal.systems/project}. */
    static String projectOf(DataStore dataStore) {
        String project = StringUtils.trimToNull(dataStore.getProjectId());
        return project != null ? project : DataResourceRights.project(dataStore.getLabels());
    }

    static Map<String, String> withProject(Map<String, String> labels, String project) {
        Map<String, String> copy = labels == null ? new HashMap<>() : new HashMap<>(labels);
        if (project == null) {
            copy.remove(LowCodeCredentials.PROJECT_LABEL);
        } else {
            copy.put(LowCodeCredentials.PROJECT_LABEL, project);
        }
        return copy;
    }

    // ── Secrets ─────────────────────────────────────────────────────────────────────────────────

    /**
     * Read-only, HELD ({@link HeldSecrets#DATASTORE_READ_LABEL}, review of 2026-11-14): sealed ordinary before,
     * it could be obtained with {@code /secret/read} alone, without {@code /datastore/read}. Handed out by
     * {@link #internalRunAccount} under {@code /datastore/read}, opened by graal-api for inspection; no copy in
     * the managed connection.
     */
    static Secret readSecret(DataStore dataStore, String value) {
        Secret secret = new Secret();
        secret.setName("Read-only credential of managed data store " + dataStore.getName());
        secret.setDescription("Read-only credential of managed data store " + dataStore.getName());
        Map<String, String> labels = new HashMap<>();
        labels.put(HeldSecrets.DATASTORE_READ_LABEL, dataStore.getId());
        secret.setLabels(labels);
        secret.setData(Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8)));
        return secret;
    }

    /**
     * Write, HELD ({@link HeldSecrets#DATASTORE_WRITE_LABEL}): neither {@code /secret/read} nor
     * {@code /secret/delete}.
     */
    static Secret writeSecret(DataStore dataStore, String value) {
        Secret secret = new Secret();
        secret.setName("Write credential of managed data store " + dataStore.getName());
        secret.setDescription("Write credential of managed data store " + dataStore.getName());
        Map<String, String> labels = new HashMap<>();
        labels.put(HeldSecrets.DATASTORE_WRITE_LABEL, dataStore.getId());
        secret.setLabels(labels);
        secret.setData(Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8)));
        return secret;
    }

    /** Administration, HELD ({@link HeldSecrets#DATASTORE_ADMIN_LABEL}): handed to nobody, opened by graal-api alone. */
    static Secret adminSecret(DataStore dataStore, String value) {
        Secret secret = new Secret();
        secret.setName("Administration credential of managed data store " + dataStore.getName());
        secret.setDescription("Administration credential of managed data store " + dataStore.getName());
        Map<String, String> labels = new HashMap<>();
        labels.put(HeldSecrets.DATASTORE_ADMIN_LABEL, dataStore.getId());
        secret.setLabels(labels);
        secret.setData(Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8)));
        return secret;
    }

    private Mono<Secret> seal(Tenant tenant, Secret secret) {
        return SystemAuthentications.runAsSystem(this.secretManagerInputPort.createSecret(tenant, secret), tenant.getId(), this.issuerOrigin);
    }

    private Mono<Void> dropSecrets(Tenant tenant, DataStore dataStore, String readId, String writeId) {
        return dropSecrets(tenant, dataStore, readId, writeId, null);
    }

    /** Removes the held secrets of the data store; a refusing vault does not fail the caller (logged). */
    private Mono<Void> dropSecrets(Tenant tenant, DataStore dataStore, String readId, String writeId, String adminId) {
        Mono<Void> read = StringUtils.isBlank(readId) ? Mono.empty() : Mono.defer(() -> this.secretManagerInputPort.internalDeleteHeldSecret(tenant, readId))
                .onErrorResume(e -> {
                    log.error("Data store {}: read secret not removed ({})", dataStore.getId(), e.getClass().getSimpleName());
                    return Mono.empty();
                })
                .then();
        Mono<Void> write = StringUtils.isBlank(writeId) ? Mono.empty() : Mono.defer(() -> this.secretManagerInputPort.internalDeleteHeldSecret(tenant, writeId))
                .onErrorResume(e -> {
                    log.error("Data store {}: held secret not removed ({})", dataStore.getId(), e.getClass().getSimpleName());
                    return Mono.empty();
                })
                .then();
        Mono<Void> admin = StringUtils.isBlank(adminId) ? Mono.empty() : Mono.defer(() -> this.secretManagerInputPort.internalDeleteHeldSecret(tenant, adminId))
                .onErrorResume(e -> {
                    log.error("Data store {}: administration secret not removed ({})", dataStore.getId(), e.getClass().getSimpleName());
                    return Mono.empty();
                })
                .then();
        return read.then(write).then(admin);
    }

    private Mono<Void> undoDeployed(Tenant tenant, DataStore dataStore, String readId, String writeId, String adminId) {
        return this.scheduler.delete(tenant, dataStore, true)
                .onErrorResume(cleanup -> {
                    log.error("Data store {}: cluster objects not removed after the creation failure", dataStore.getId(), cleanup);
                    return Mono.empty();
                })
                .then(Mono.defer(() -> dropSecrets(tenant, dataStore, readId, writeId, adminId)));
    }

    // ── Modification, scaling ───────────────────────────────────────────────────────────────────

    /**
     * NOT {@code @Transactional} (review of 2026-11-14): scaling down drains a member and waits for its pod to
     * be gone (up to 2 × {@code graal.datastore.scale-down.timeout}) — an R2DBC transaction open that long held
     * a connection of the pool and the tenant lock. The cluster actions of a scale-down go first, OUTSIDE any
     * transaction; then a SHORT transaction writes the row. Scaling up, for its part, keeps quota (tenant lock),
     * StatefulSet and row in the same short transaction: patching a StatefulSet does not block.
     */
    @Override
    public Mono<DataStore> updateDataStore(Tenant tenant, DataStore current, DataStore next) {
        return this.rbacService.doIfPermission(tenant, CommonActions.DATASTORE, current.getId(), CommonActions.DATASTORE_EDIT,
                Mono.defer(() -> {
                    immutable("engine", current.getEngine(), DataStoreEngines.normalise(next.getEngine()));
                    immutable("infrastructure_id", current.getInfrastructureId(), next.getInfrastructureId());
                    immutable("instance_type", current.getInstanceType(), next.getInstanceType());
                    immutable("storage_size", current.getStorageSize(), next.getStorageSize());
                    immutable("storage_class", current.getStorageClass(), next.getStorageClass());
                    if (next.getOptions() != null && !Objects.equals(current.getEngine(), next.getOptions().engine())) {
                        throw DataStorePolicies.invalid("options.engine can not be changed");
                    }
                    if (next.getOptions() instanceof Neo4jDataStoreOptions o && o.getEdition() != null
                            && !Objects.equals(DataStoreEngines.edition(current), o.getEdition())) {
                        throw DataStorePolicies.invalid("options.edition can not be changed");
                    }
                    if (StringUtils.isBlank(next.getName()) || next.getName().length() > 255) {
                        throw DataStorePolicies.invalid("name is required (255 characters at most)");
                    }
                    String wanted = !Objects.equals(StringUtils.trimToNull(next.getProjectId()), current.getProjectId())
                            ? StringUtils.trimToNull(next.getProjectId())
                            : DataResourceRights.project(next.getLabels());
                    Map<String, String> newLabels = withProject(next.getLabels(), wanted);
                    EcphoriaDataStoreOptions access = ecphoriaAccessChange(current, next);
                    return DataResourceRights.doIfCanAttach(this.rbacService, tenant, newLabels, current.getLabels(),
                            Mono.defer(() -> rescaleAndSave(tenant, current, next, () -> applyAccess(tenant, current, access).then(Mono.defer(() -> {
                                current.setName(next.getName().strip());
                                current.setDescription(next.getDescription());
                                current.setProjectId(wanted);
                                current.setLabels(newLabels);
                                if (access != null) {
                                    current.setOptions(access);
                                }
                                current.setUpdated(this.instantFactory.now());
                                return this.repository.updateDataStore(tenant, current);
                            })))));
                }))
                .flatMap(d -> withStatus(tenant, d));
    }

    /**
     * ADR 0126: after the creation of an Ecphoria data store, {@code client_keys} and {@code external_clients}
     * can be modified; {@code embedding} and {@code lexical_profile} never (changing them would invalidate the
     * index): 400 {@code DATASTORE_OPTIONS_IMMUTABLE} saying why. Returns the normalized options to set, or
     * {@code null} when nothing changes on the access side (other engine, absent options, same keys and same
     * clients: no action, no restart).
     */
    static EcphoriaDataStoreOptions ecphoriaAccessChange(DataStore current, DataStore next) {
        if (!(current.getOptions() instanceof EcphoriaDataStoreOptions before) || !(next.getOptions() instanceof EcphoriaDataStoreOptions after)) {
            return null;
        }
        after.validate();
        if (!Objects.equals(before.indexSettings(), after.indexSettings())) {
            throw StandardErrorCodes.DATASTORE_OPTIONS_IMMUTABLE.wrapAsException(
                    "options.embedding and options.lexical_profile are fixed at creation: the vectors and tokens already written would no longer match"
                            + " the queries, so the index would be invalid. Create a new data store with the other settings and re-import the documents");
        }
        return Objects.equals(before.accessSettings(), after.accessSettings()) ? null : after;
    }

    /**
     * The client keys and external clients of an already created Ecphoria data store: reads back the three
     * generated keys (vault, internally), then asks the cluster to re-render the digest Secret and the
     * NetworkPolicy. 501 without a scheduler or without this action for the engine; 400 if the data store is not
     * yet deployed. Empty when {@code access} is {@code null}.
     */
    private Mono<Void> applyAccess(Tenant tenant, DataStore current, EcphoriaDataStoreOptions access) {
        if (access == null) {
            return Mono.empty();
        }
        if (this.scheduler == null) {
            return Mono.error(new FeatureDisabledException("datastore." + current.getEngine()));
        }
        if (StringUtils.isAnyBlank(current.getReadSecretId(), current.getWriteSecretId(), current.getAdminSecretId())) {
            return Mono.error(DataStorePolicies.invalid("the data store is not deployed yet: its keys can be changed once it is"));
        }
        DataStore updated = new DataStore();
        org.springframework.beans.BeanUtils.copyProperties(current, updated);
        updated.setOptions(access);
        return Mono.zip(openHeld(tenant, current.getReadSecretId()), openHeld(tenant, current.getWriteSecretId()), openHeld(tenant, current.getAdminSecretId()))
                .switchIfEmpty(Mono.error(() -> DataStorePolicies.invalid("a generated key of the data store is missing")))
                .flatMap(keys -> this.scheduler.updateAccess(tenant, updated,
                        new graal.systems.system.DataStoreCredentials(keys.getT2(), keys.getT1(), keys.getT3())));
    }

    private static void immutable(String field, String before, String after) {
        if (after != null && !after.isBlank() && !Objects.equals(before, after.strip())) {
            throw DataStorePolicies.invalid(field + " can not be changed");
        }
    }

    /**
     * The new replication, within the bounds of the policy, then the row ({@code save}). Scaling up a RUNNING
     * data store passes the quota on the difference then patches the StatefulSet, in the short transaction of
     * the row; scaling down (lot 9) performs its cluster actions BEFORE and OUTSIDE any transaction, then the
     * row in a short transaction. Sets the replication on {@code current} only when the actions succeeded.
     */
    private Mono<DataStore> rescaleAndSave(Tenant tenant, DataStore current, DataStore next, java.util.function.Supplier<Mono<DataStore>> save) {
        DataStoreReplication wanted = next.getReplication();
        if (wanted == null || (Objects.equals(wanted.getReplicas(), current.getReplication() == null ? null : current.getReplication().getReplicas())
                && Objects.equals(wanted.getCopies(), current.getReplication() == null ? null : current.getReplication().getCopies()))) {
            return inTransaction(Mono.defer(save));
        }
        DataStoreReplication merged = new DataStoreReplication(
                wanted.getReplicas() == null ? current.wantedReplicas() : wanted.getReplicas(),
                wanted.getCopies() == null ? current.wantedCopies() : wanted.getCopies());
        String edition = DataStoreEngines.edition(current);
        return this.policies.effective(tenant, current.getEngine()).flatMap(policy -> {
            DataStore probe = new DataStore();
            probe.setEngine(current.getEngine());
            probe.setOptions(current.getOptions());
            probe.setReplication(new DataStoreReplication(merged.getReplicas(), merged.getCopies()));
            DataStorePolicies.validateRequest(probe, policy, edition);
            int before = current.wantedReplicas();
            int after = merged.getReplicas();
            if (after > before && this.engines.find(current.getEngine()).map(e -> !e.scalesUp(current)).orElse(false)) {
                // Ecphoria: the composition of the Raft group is set at first startup; one more node would be a
                // SEPARATE data store behind the same Service. Better to refuse than to split the data.
                return Mono.error(new FeatureDisabledException("datastore." + current.getEngine() + ".scale-up"));
            }
            if (after < before) {
                // Cluster actions first, outside any transaction; a failure leaves the row intact (replaying the PATCH resumes).
                return scaleDown(tenant, current, before, after)
                        .then(Mono.defer(() -> inTransaction(Mono.fromRunnable(() -> current.setReplication(merged)).then(Mono.defer(save)))));
            }
            Mono<Void> applied = Mono.empty();
            if (after > before && !current.isStopped()) {
                if (this.scheduler == null) {
                    return Mono.error(new FeatureDisabledException("datastore." + current.getEngine()));
                }
                DataStore grown = copyWithReplicas(current, after);
                applied = Mono.defer(() -> this.quotaGuard.admit(tenant, grown, after - before))
                        .then(Mono.defer(() -> this.scheduler.scale(tenant, grown, after)));
            }
            return inTransaction(applied.then(Mono.fromRunnable(() -> current.setReplication(merged))).then(Mono.defer(save)));
        });
    }

    /**
     * The short transactions of the modification (review of 2026-11-14); absent from the tests that build this
     * manager by hand.
     */
    private org.springframework.transaction.ReactiveTransactionManager transactionManager;

    @Autowired(required = false)
    void setTransactionManager(org.springframework.transaction.ReactiveTransactionManager transactionManager) {
        this.transactionManager = transactionManager;
    }

    private <T> Mono<T> inTransaction(Mono<T> work) {
        return this.transactionManager == null ? work
                : org.springframework.transaction.reactive.TransactionalOperator.create(this.transactionManager).transactional(work);
    }

    /**
     * SCALING DOWN (ADR 0120 §3, lot 9), behind the runtime flag {@code graal.datastore.scale-down.enabled}
     * (false: 501 {@code datastore.scale-down}) and for an engine that can remove a member (otherwise 501
     * {@code datastore.<engine>.scale-down}). ONE step at a time (400 otherwise), data store running (400
     * otherwise): engine-specific draining under the administration account (Qdrant: the write key) over pinned
     * TLS, StatefulSet − 1, departure of the pod awaited then volume of the removed ordinal deleted (otherwise
     * an old cluster state would come back at the next scale-up), finally the member forgotten by the cluster. A
     * failure along the way leaves the replication unchanged: replaying the PATCH resumes (each step is
     * idempotent).
     */
    Mono<Void> scaleDown(Tenant tenant, DataStore current, int before, int after) {
        if (!this.scaleDownEnabled) {
            return Mono.error(new FeatureDisabledException(SCALE_DOWN_FEATURE));
        }
        DataStoreEngine engine = this.engines.find(current.getEngine()).orElse(null);
        if (engine == null || !engine.scalesDown(current)) {
            return Mono.error(new FeatureDisabledException("datastore." + current.getEngine() + ".scale-down"));
        }
        if (before - after != 1) {
            return Mono.error(DataStorePolicies.invalid("replication.replicas goes down one replica at a time (" + before + " to " + (before - 1) + ")"));
        }
        if (current.isStopped()) {
            return Mono.error(DataStorePolicies.invalid("a stopped data store scales down only once started (its members must drain)"));
        }
        if (this.scheduler == null) {
            return Mono.error(new FeatureDisabledException("datastore." + current.getEngine()));
        }
        String host = current.getEndpoints() == null || current.getEndpoints().isEmpty() ? null : current.getEndpoints().get(0).getHost();
        String adminId = StringUtils.defaultIfBlank(current.getAdminSecretId(), current.getWriteSecretId());
        if (host == null || StringUtils.isAnyBlank(current.getTlsCertificate(), adminId)) {
            return Mono.error(DataStorePolicies.invalid("the data store is not deployed yet"));
        }
        int ordinal = after;
        DataStore shrunk = copyWithReplicas(current, after);
        return Mono.defer(() -> this.secretManagerInputPort.internalOpenHeldSecret(tenant, adminId))
                .map(s -> new String(Base64.getDecoder().decode(s.getData()), StandardCharsets.UTF_8))
                .switchIfEmpty(Mono.error(() -> DataStorePolicies.invalid("the administration account of the data store is missing")))
                .flatMap(admin -> engine.drain(current, host, admin, current.getTlsCertificate(), ordinal, this.scaleDownTimeout)
                        .then(Mono.defer(() -> this.scheduler.scale(tenant, shrunk, after)))
                        .then(Mono.defer(() -> this.scheduler.retire(tenant, shrunk, ordinal, this.scaleDownTimeout)))
                        .then(Mono.defer(() -> engine.forget(current, host, admin, current.getTlsCertificate(), ordinal))))
                .doOnSuccess(v -> log.info("Data store {}: member {} removed ({} → {} replicas)", current.getId(), ordinal, before, after));
    }

    private static DataStore copyWithReplicas(DataStore dataStore, int replicas) {
        DataStore copy = new DataStore();
        org.springframework.beans.BeanUtils.copyProperties(dataStore, copy);
        copy.setReplication(new DataStoreReplication(replicas, dataStore.wantedCopies()));
        return copy;
    }

    // ── Deletion, start, stop ──────────────────────────────────────────────────────────────

    @Override
    public Mono<DataStore> deleteDataStore(Tenant tenant, String id, boolean purge) {
        return this.rbacService.doIfPermission(tenant, CommonActions.DATASTORE, id, CommonActions.DATASTORE_DELETE,
                this.repository.findDataStoreById(tenant, id)
                        .flatMap(d -> (this.scheduler == null ? Mono.<Void>empty() : this.scheduler.delete(tenant, d, purge))
                                .then(Mono.defer(() -> forgetConnection(tenant, d)))
                                .then(Mono.defer(() -> dropSecrets(tenant, d, d.getReadSecretId(), d.getWriteSecretId(), d.getAdminSecretId())))
                                .then(Mono.defer(() -> this.repository.deleteDataStore(tenant, d.getId())))
                                .then(Mono.defer(() -> this.quotaManagerInputPort.incrementOrDecrementValueForQuota(tenant, Quotas.DATASTORES_MAX, -1)))
                                .then(Mono.defer(() -> this.rbacService.forgetResource(tenant, CommonActions.DATASTORE, d.getId())))
                                .thenReturn(d)));
    }

    private Mono<Void> forgetConnection(Tenant tenant, DataStore dataStore) {
        ManagedConnectionsInputPort port = this.managedConnections.getIfAvailable();
        return port == null ? Mono.empty() : port.forget(tenant, ManagedResource.DATASTORE, dataStore.getId())
                .onErrorResume(e -> {
                    log.warn("Data store {}: managed connection not removed ({})", dataStore.getId(), e.getClass().getSimpleName());
                    return Mono.empty();
                });
    }

    /** All its replicas; a stopped data store goes through the resource quota again under the tenant lock. */
    @Override
    @Transactional
    public Mono<DataStore> startDataStore(Tenant tenant, String id) {
        return this.rbacService.doIfPermission(tenant, CommonActions.DATASTORE, id, CommonActions.DATASTORE_EDIT,
                this.repository.findDataStoreById(tenant, id)
                        .flatMap(d -> {
                            if (this.scheduler == null) {
                                return Mono.error(new FeatureDisabledException("datastore." + d.getEngine()));
                            }
                            Mono<Void> admitted = d.isStopped() ? this.quotaGuard.admit(tenant, d) : Mono.empty();
                            return admitted
                                    .then(Mono.defer(() -> this.repository.markDataStoreStopped(tenant, d.getId(), false)))
                                    .then(Mono.defer(() -> this.scheduler.start(tenant, d)))
                                    .then(Mono.fromSupplier(() -> {
                                        d.setStopped(false);
                                        return d;
                                    }));
                        }));
    }

    /** Zero replicas, volumes kept; the data store leaves the sum of the resource quotas. */
    @Override
    public Mono<DataStore> stopDataStore(Tenant tenant, String id) {
        return this.rbacService.doIfPermission(tenant, CommonActions.DATASTORE, id, CommonActions.DATASTORE_EDIT,
                this.repository.findDataStoreById(tenant, id)
                        .flatMap(d -> {
                            if (this.scheduler == null) {
                                return Mono.error(new FeatureDisabledException("datastore." + d.getEngine()));
                            }
                            return this.scheduler.stop(tenant, d)
                                    .then(Mono.defer(() -> this.repository.markDataStoreStopped(tenant, d.getId(), true)))
                                    .then(Mono.fromSupplier(() -> {
                                        d.setStopped(true);
                                        return d;
                                    }));
                        }));
    }

    @Override
    public Mono<PagedLogs> getLogs(Tenant tenant, String id, String cursor) {
        return this.rbacService.doIfPermission(tenant, CommonActions.DATASTORE, id, CommonActions.DATASTORE_READ,
                this.repository.findDataStoreById(tenant, id)
                        .flatMap(d -> this.scheduler == null
                                ? Mono.<PagedLogs>error(new FeatureDisabledException("datastore." + d.getEngine()))
                                : this.scheduler.getLogs(tenant, d, cursor)));
    }

    @Override
    public Mono<graal.systems.system.DataStoreRunAccount> internalRunAccount(Tenant tenant, String id, String identityId, boolean write) {
        return this.repository.findDataStoreById(tenant, id)
                .switchIfEmpty(Mono.error(() -> jobInvalid("the data store " + id + " does not exist in this tenant")))
                .flatMap(d -> {
                    DataStoreEngine engine = this.engines.find(d.getEngine()).orElse(null);
                    if (engine == null) {
                        return Mono.error(jobInvalid("the data store " + id + " has an engine that is not served (" + d.getEngine() + ")"));
                    }
                    if (StringUtils.isBlank(identityId)) {
                        return Mono.error(jobInvalid("a run binds the managed data store " + id + " only under an identity (identity_id)"));
                    }
                    boolean edit = write || engine.singleAccount(d);
                    String action = edit ? CommonActions.DATASTORE_EDIT : CommonActions.DATASTORE_READ;
                    String endpointName = engine.restEndpoint(d);
                    graal.systems.system.DataStoreEndpoint endpoint = d.getEndpoints() == null ? null : d.getEndpoints().stream()
                            .filter(e -> endpointName.equals(e.getName())).findFirst().orElse(null);
                    // Both secrets are HELD (review of 2026-11-14): only this path hands them out, after the permission of
                    // the identity. Single account (Neo4j Community): the write secret, under /datastore/edit.
                    String secretId = edit ? d.getWriteSecretId() : d.getReadSecretId();
                    if (endpoint == null || StringUtils.isAnyBlank(d.getTlsCertificate(), secretId)) {
                        return Mono.error(jobInvalid("the managed data store " + id + " is not deployed yet"));
                    }
                    String why = (write ? "writes into" : "reads") + " the managed data store " + id + ": the identity " + identityId
                            + " of the job needs " + action + " on " + CommonActions.DATASTORE + " " + id
                            + (edit && !write ? " (" + d.getEngine() + " has a single account)" : "");
                    Mono<String> password = openHeld(tenant, secretId);
                    return this.rbacService.hasPermission(tenant, graal.systems.security.rbac.Scope.of(CommonActions.DATASTORE, id, action), "client", identityId)
                            .defaultIfEmpty(false)
                            .flatMap(granted -> granted ? password : Mono.<String>error(jobInvalid(why)))
                            .switchIfEmpty(Mono.error(() -> jobInvalid("the credential of the managed data store " + id + " is missing")))
                            .map(secret -> new graal.systems.system.DataStoreRunAccount(d.getEngine(), endpoint.getUrl(), endpoint.getHost(),
                                    endpoint.getPort() == null ? 0 : endpoint.getPort(),
                                    StringUtils.defaultString(write ? engine.writeUsername(d) : engine.readUsername(d)), secret, d.getTlsCertificate()));
                });
    }

    private static graal.systems.core.InternalException jobInvalid(String reason) {
        return StandardErrorCodes.JOB_INVALID.wrapAsException(reason);
    }

    /**
     * The value of a HELD secret of the data store, opened by graal-api alone; empty if the secret does not exist
     * or is not held.
     */
    private Mono<String> openHeld(Tenant tenant, String secretId) {
        return Mono.defer(() -> this.secretManagerInputPort.internalOpenHeldSecret(tenant, secretId))
                .map(s -> new String(Base64.getDecoder().decode(s.getData()), StandardCharsets.UTF_8));
    }

    /**
     * The collections, indexes or labels of the data store, read by graal-api with the READ secret (HELD, opened
     * internally: reading the data store does not require reading its secret, and the value does not leave
     * graal-api) over TLS pinned on ITS certificate; Neo4j Community, with a single account, with that account
     * in a {@code READ} session (ADR 0120 §5). 501 {@code datastore.<engine>.inspect} for an engine that cannot.
     */
    @Override
    public Mono<DataStoreInspection> inspectDataStore(Tenant tenant, String id) {
        return this.rbacService.doIfPermission(tenant, CommonActions.DATASTORE, id, CommonActions.DATASTORE_READ,
                this.repository.findDataStoreById(tenant, id)
                        .flatMap(d -> {
                            DataStoreEngine engine = this.engines.require(d.getEngine());
                            String host = d.getEndpoints() == null || d.getEndpoints().isEmpty() ? null : d.getEndpoints().get(0).getHost();
                            String secretId = engine.singleAccount(d) ? d.getWriteSecretId() : d.getReadSecretId();
                            if (host == null || StringUtils.isAnyBlank(d.getTlsCertificate(), secretId)) {
                                return Mono.error(DataStorePolicies.invalid("the data store is not deployed yet"));
                            }
                            return openHeld(tenant, secretId)
                                    .switchIfEmpty(Mono.error(() -> DataStorePolicies.invalid("the read-only account of the data store is missing")))
                                    .flatMap(read -> engine.inspect(d, host, read, d.getTlsCertificate())
                                            .onErrorMap(DataStoreManager::isTransportFailure, e -> unreachable(d, e)));
                        }));
    }

    /**
     * A TRANSPORT error to the data store (connection refused, timeout, TLS, truncated response): its own or one
     * of its causes is a {@link java.io.IOException} (including the one carried by a web client request error)
     * or a {@link java.util.concurrent.TimeoutException}. An already explicit error
     * ({@link graal.systems.core.InternalException}: 400, 501…) is never one.
     */
    static boolean isTransportFailure(Throwable error) {
        if (error instanceof graal.systems.core.InternalException) {
            return false;
        }
        for (Throwable t = error; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof java.io.IOException || t instanceof java.util.concurrent.TimeoutException) {
                return true;
            }
        }
        return false;
    }

    /**
     * 502 {@code DATASTORE_UNREACHABLE} (ADR 0120, 2026-11-16; before: anonymous 500, noted by the end-to-end
     * test bench of 2026-11-14). The message names the data store and the error type, never the host, the port
     * or the secret; the whole cause goes to the log.
     */
    private static graal.systems.core.BadGatewayException unreachable(DataStore dataStore, Throwable error) {
        log.warn("inspection of the data store {} failed in transport", dataStore.getId(), error);
        return StandardErrorCodes.DATASTORE_UNREACHABLE.badGateway(dataStore.getId(), error.getClass().getSimpleName());
    }
}
