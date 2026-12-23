package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Secret;
import graal.systems.core.SystemAuthentications;
import graal.systems.core.Tenant;
import graal.systems.core.date.InstantFactory;
import graal.systems.system.*;
import graal.systems.system.adapter.BucketRepositoryAdapter;
import graal.systems.system.adapter.DataConnectionRepositoryAdapter;
import graal.systems.system.adapter.DataStoreRepositoryAdapter;
import graal.systems.system.adapter.DataWarehouseRepositoryAdapter;
import graal.systems.system.adapter.StreamRepositoryAdapter;
import graal.systems.system.adapter.StreamSchedulerAdapter;
import graal.systems.system.adapter.TenantRegistryAdapter;
import graal.systems.system.port.ManagedConnectionsInputPort;
import graal.systems.system.port.SecretManagerInputPort;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * "Any creation of a bucket, stream, warehouse… creates a connection and is bound to it" (Vincent's feedback of
 * 2026-11-04, ADR 0108). For each data resource MANAGED by graal and attached to a project
 * ({@code graal.systems/project}): ONE platform connection ({@code managed}) in that project, which designates
 * the
 * resource ({@code data_warehouse_id}, {@code stream_id}, {@code bucket_id}) — and the resource returns its
 * {@code connection_id}.
 *
 * <ul>
 *   <li><b>Managed database</b> (PostgreSQL, MySQL, MariaDB): the READ-ONLY account that graal created
 *       ({@code graal_ro}), its password copied into a secret of the connection, sealed by the vault (ADR 0015)
 *       and bound
 *       to the project and the destination ({@code lowcode-host}) like any connection secret. The superuser
 *       never leaves
 *       the customer's namespace. No value is returned or logged: the response carries only {@code
 *       secret_id}.</li>
 *   <li><b>Dedicated Trino, Starburst</b>: type {@code trino}, same read-only account, same secret rule.</li>
 *   <li><b>Managed stream</b> (Kafka, Pulsar): types {@code kafka}, {@code pulsar}, the Service's bootstrap
 *     address; the
 *       engine has no authentication, hence no secret.</li>
 *   <li><b>Managed bucket</b>: type {@code s3} and {@code bucket_id}; the bucket carries its credentials (no
 *     secret).</li>
 *   <li><b>Managed store</b> (ADR 0120): types {@code neo4j|milvus|qdrant|opensearch} and {@code data_store_id},
 *     WITHOUT
 *       secret (review of 2026-11-14): the store's accounts are held and only go out through a run's
 *       binding.</li>
 * </ul>
 *
 * <p><b>Without a project</b>: no connection (a connection is the object of a project); attaching the resource
 * later
 * creates it, detaching it removes it, changing its project moves it. <b>Deletion</b>: the connection and its
 * secret go
 * with the resource ({@link #forget}). Uniqueness guaranteed by the database (partial unique indexes): two
 * concurrent
 * creations do not put two rows.</p>
 */
@Slf4j
@Service
public class ManagedConnections implements ManagedConnectionsInputPort {

    /** The label that links the secret of a platform connection to its connection. */
    public static final String CONNECTION_LABEL = "graal.systems/connection";

    private final DataConnectionRepositoryAdapter connections;
    private final SecretManagerInputPort secrets;
    private final InstantFactory instantFactory;
    private final ObjectProvider<DataWarehouseRepositoryAdapter> dataWarehouses;
    private final ObjectProvider<StreamRepositoryAdapter> streams;
    private final ObjectProvider<BucketRepositoryAdapter> buckets;
    private final ObjectProvider<StreamSchedulerAdapter> streamScheduler;
    private final ObjectProvider<TenantRegistryAdapter> tenants;

    @Setter
    @Value("${keycloak.issuers:}")
    private String issuerOrigin;

    public ManagedConnections(DataConnectionRepositoryAdapter connections, SecretManagerInputPort secrets, InstantFactory instantFactory,
                              ObjectProvider<DataWarehouseRepositoryAdapter> dataWarehouses, ObjectProvider<StreamRepositoryAdapter> streams,
                              ObjectProvider<BucketRepositoryAdapter> buckets, ObjectProvider<StreamSchedulerAdapter> streamScheduler,
                              ObjectProvider<TenantRegistryAdapter> tenants) {
        this.connections = connections;
        this.secrets = secrets;
        this.instantFactory = instantFactory;
        this.dataWarehouses = dataWarehouses;
        this.streams = streams;
        this.buckets = buckets;
        this.streamScheduler = streamScheduler;
        this.tenants = tenants;
    }

    /**
     * The connection type of a MANAGED warehouse, or {@code null} if graal does not manage it (external, schema of
     * the
     * platform's Trino): the same rule as the warehouse's destination policy
     * ({@code JdbcDataWarehouseSqlAdapter#policyFor}).
     */
    public static String connectionTypeOf(DataWarehouse dataWarehouse) {
        if (dataWarehouse == null || !DataWarehouseManager.MANAGED.equals(dataWarehouse.getType())) {
            return null;
        }
        if (DataWarehouseEngines.isDedicatedSqlEngine(dataWarehouse)) {
            return DataConnection.TRINO;
        }
        if (dataWarehouse.getOptions() instanceof PostgreSQLOptions) {
            return DataConnection.POSTGRESQL;
        }
        if (dataWarehouse.getOptions() instanceof MySQLOptions) {
            return DataConnection.MYSQL;
        }
        if (dataWarehouse.getOptions() instanceof MariaDBOptions) {
            return DataConnection.MARIADB;
        }
        return null;
    }

    static String connectionTypeOf(Stream stream) {
        if (stream == null || !StreamManager.MANAGED.equals(stream.getType())) {
            return null;
        }
        if (stream.getOptions() instanceof KafkaOptions) {
            return DataConnection.KAFKA;
        }
        if (stream.getOptions() instanceof PulsarOptions) {
            return DataConnection.PULSAR;
        }
        return null;
    }

    // ── What an operation did ─────────────────────────────────────────────────────────────

    enum Outcome { CREATED, PRESENT, UNATTACHED, REMOVED }

    record Result(Outcome outcome, DataConnection connection) {
    }

    // ── Warehouse ───────────────────────────────────────────────────────────────────────────────

    @Override
    public Mono<DataConnection> ensure(Tenant tenant, DataWarehouse dataWarehouse) {
        return reconcile(tenant, dataWarehouse).mapNotNull(Result::connection);
    }

    Mono<Result> reconcile(Tenant tenant, DataWarehouse dataWarehouse) {
        String type = connectionTypeOf(dataWarehouse);
        if (type == null) {
            return Mono.empty();
        }
        return reconcile(tenant, ManagedResource.DATAWAREHOUSE, dataWarehouse.getId(), DataResourceRights.project(dataWarehouse.getLabels()), project -> {
            DataConnection c = base(dataWarehouse.getId(), project, dataWarehouse.getName(), "data warehouse", dataWarehouse.getOwner());
            c.setType(type);
            c.setDataWarehouseId(dataWarehouse.getId());
            c.setUsername(dataWarehouse.getUsername());
            if (dataWarehouse.getOptions() instanceof ExternalDataWarehouseOptions o) {
                c.setHost(lower(o.getHost()));
                c.setPort(o.getPort());
                c.setDatabase(o.getDatabase());
                // Encrypted from a run; graal-api, for its part, ALWAYS pins the warehouse's certificate (verify-full).
                c.setSslMode("require");
            } else if (dataWarehouse.getOptions() instanceof ManagedDataWarehouseOptions o) {
                c.setHost(lower(o.getHost()));
                c.setPort(o.getPort());
            }
            return c;
        }, () -> StringUtils.isBlank(dataWarehouse.getPassword()) ? Mono.empty() : openAsSystem(tenant, dataWarehouse.getPassword()));
    }

    // ── Flux ───────────────────────────────────────────────────────────────────────────────────

    @Override
    public Mono<DataConnection> ensure(Tenant tenant, Stream stream) {
        return reconcile(tenant, stream).mapNotNull(Result::connection);
    }

    Mono<Result> reconcile(Tenant tenant, Stream stream) {
        String type = connectionTypeOf(stream);
        if (type == null) {
            return Mono.empty();
        }
        StreamSchedulerAdapter scheduler = this.streamScheduler.getIfAvailable();
        Mono<String> address = scheduler == null ? Mono.empty() : scheduler.relayAddress(tenant, stream).onErrorResume(e -> {
            log.warn("Stream {}: unreadable bootstrap address, connection without a host ({})", stream.getId(), e.getClass().getSimpleName());
            return Mono.empty();
        });
        return address.defaultIfEmpty("").flatMap(bootstrap ->
                reconcile(tenant, ManagedResource.STREAM, stream.getId(), DataResourceRights.project(stream.getLabels()), project -> {
                    DataConnection c = base(stream.getId(), project, stream.getName(), "stream", stream.getOwner());
                    c.setType(type);
                    c.setStreamId(stream.getId());
                    hostPort(c, bootstrap);
                    return c;
                }, Mono::empty));
    }

    /** {@code <host>:<port>} or {@code pulsar://<host>:<port>} (the scheduler's bootstrap address). */
    static void hostPort(DataConnection c, String address) {
        String a = address == null ? "" : address.replaceFirst("^[a-z+]+://", "");
        int colon = a.lastIndexOf(':');
        if (colon > 0) {
            c.setHost(lower(a.substring(0, colon)));
            try {
                c.setPort(Integer.parseInt(a.substring(colon + 1)));
            } catch (NumberFormatException e) {
                c.setPort(null);
            }
        } else if (!a.isBlank()) {
            c.setHost(lower(a));
        }
    }

    // ── Bucket ─────────────────────────────────────────────────────────────────────────────────

    @Override
    public Mono<DataConnection> ensure(Tenant tenant, Bucket bucket) {
        return reconcile(tenant, bucket).mapNotNull(Result::connection);
    }

    Mono<Result> reconcile(Tenant tenant, Bucket bucket) {
        if (bucket == null || !(bucket.getUri() instanceof ManagedS3Uri)) {
            return Mono.empty();
        }
        return reconcile(tenant, ManagedResource.BUCKET, bucket.getId(), DataResourceRights.project(bucket.getLabels()), project -> {
            DataConnection c = base(bucket.getId(), project, bucket.getName(), "bucket", bucket.getOwner());
            c.setType(DataConnection.S3);
            c.setBucketId(bucket.getId());
            return c;
        }, Mono::empty);
    }

    // ── Store (ADR 0120) ─────────────────────────────────────────────────────────────────────

    /** The stores (ADR 0120); absent from the tests that build this backfill by hand. */
    private DataStoreRepositoryAdapter dataStores;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setDataStores(DataStoreRepositoryAdapter dataStores) {
        this.dataStores = dataStores;
    }

    /**
     * The connection type of a managed store: its engine ({@code neo4j}, {@code milvus}, {@code qdrant},
     * {@code opensearch}).
     */
    static String connectionTypeOf(DataStore dataStore) {
        return dataStore == null || dataStore.getEngine() == null || !DataConnection.DATASTORES.contains(dataStore.getEngine())
                ? null : dataStore.getEngine();
    }

    /**
     * The store designated by {@code data_store_id}, reached at the host and port of its FIRST address (REST for
     * Qdrant),
     * with its READ-ONLY account (or key) copied into a secret of the connection; the write account never goes
     * there (it remains a HELD secret, ADR 0120).
     */
    @Override
    public Mono<DataConnection> ensure(Tenant tenant, DataStore dataStore) {
        return reconcile(tenant, dataStore).mapNotNull(Result::connection);
    }

    Mono<Result> reconcile(Tenant tenant, DataStore dataStore) {
        String type = connectionTypeOf(dataStore);
        if (type == null) {
            return Mono.empty();
        }
        return reconcile(tenant, ManagedResource.DATASTORE, dataStore.getId(), StringUtils.trimToNull(dataStore.getProjectId()), project -> {
            DataConnection c = base(dataStore.getId(), project, dataStore.getName(), "data store", dataStore.getOwner());
            c.setType(type);
            c.setDataStoreId(dataStore.getId());
            if (dataStore.getEndpoints() != null && !dataStore.getEndpoints().isEmpty()) {
                c.setHost(lower(dataStore.getEndpoints().get(0).getHost()));
                c.setPort(dataStore.getEndpoints().get(0).getPort());
            }
            return c;
        // Security review of 2026-11-14: NO secret. Copied here, the read account (and for Neo4j Community the
        // superuser) opened up through /secret/read alone; the store's accounts are held, handed to runs by
        // DataStoreManager#internalRunAccount under /datastore/read or /datastore/edit, and both the test and the
        // inspection
        // of the connection go through graal-api (DataConnectionManager → DataStoreManager).
        }, Mono::empty);
    }

    // ── The core: a resource, its project, its connection ──────────────────────────────────────

    /**
     * Brings the resource to "one platform connection in its project": those of another project go (the
     * resource changed project), that of the right project stays, otherwise it is created — with the secret opened
     * by
     * {@code secret} copied into a secret of the connection. Without a project: all go.
     */
    private Mono<Result> reconcile(Tenant tenant, ManagedResource kind, String resourceId, String project,
                                   java.util.function.Function<String, DataConnection> template, Supplier<Mono<Secret>> secret) {
        return this.connections.findConnectionsByResource(tenant, kind, resourceId)
                .filter(DataConnection::platformManaged)
                .collectList()
                .flatMap(existing -> {
                    List<DataConnection> stale = existing.stream().filter(c -> project == null || !project.equals(c.getProjectId())).toList();
                    DataConnection kept = existing.stream().filter(c -> project != null && project.equals(c.getProjectId())).findFirst().orElse(null);
                    Mono<Void> removed = Flux.fromIterable(stale).concatMap(c -> remove(tenant, c)).then();
                    if (project == null) {
                        return removed.thenReturn(new Result(stale.isEmpty() ? Outcome.UNATTACHED : Outcome.REMOVED, null));
                    }
                    if (kept != null) {
                        return removed.thenReturn(new Result(Outcome.PRESENT, kept));
                    }
                    return removed.then(create(tenant, kind, resourceId, template.apply(project), secret));
                });
    }

    private Mono<Result> create(Tenant tenant, ManagedResource kind, String resourceId, DataConnection c, Supplier<Mono<Secret>> secret) {
        return secret.get()
                .flatMap(source -> companion(tenant, c, source).map(java.util.Optional::of))
                .defaultIfEmpty(java.util.Optional.empty())
                .flatMap(companion -> {
                    companion.ifPresent(s -> c.setSecretId(s.getId()));
                    return this.connections.createConnection(tenant, c)
                            .map(created -> new Result(Outcome.CREATED, created))
                            // Unique index: another creation (backfill, second replica) got there first.
                            // Our secret goes, the connection already set is the resource's.
                            .onErrorResume(e -> Mono.justOrEmpty(companion).flatMap(s -> deleteSecret(tenant, s.getId())).then(
                                    this.connections.findConnectionsByResource(tenant, kind, resourceId)
                                            .filter(x -> x.platformManaged() && c.getProjectId().equals(x.getProjectId()))
                                            .next()
                                            .map(x -> new Result(Outcome.PRESENT, x))
                                            .switchIfEmpty(Mono.error(e))));
                });
    }

    /** The connection's secret: the resource's value, copied and sealed, bound to the project and the destination. */
    private Mono<Secret> companion(Tenant tenant, DataConnection c, Secret source) {
        if (source.getData() == null) {
            return Mono.empty();
        }
        Secret secret = new Secret();
        secret.setName("Connection " + c.getName() + " (managed by graal)");
        secret.setDescription("Credentials of the connection graal manages for " + c.getDescription());
        Map<String, String> labels = new HashMap<>();
        labels.put(LowCodeCredentials.PROJECT_LABEL, c.getProjectId());
        labels.put(CONNECTION_LABEL, c.getId());
        String destination = c.destination();
        if (destination != null && LowCodeCredentials.isCanonicalHost(destination)) {
            labels.put(LowCodeCredentials.SECRET_HOST_LABEL, destination);
        }
        secret.setLabels(labels);
        secret.setData(source.getData());
        return SystemAuthentications.runAsSystem(this.secrets.createSecret(tenant, secret), tenant.getId(), this.issuerOrigin);
    }

    private Mono<Secret> openAsSystem(Tenant tenant, String secretId) {
        return SystemAuthentications.runAsSystem(this.secrets.findSecretById(tenant, secretId), tenant.getId(), this.issuerOrigin);
    }

    private Mono<Void> deleteSecret(Tenant tenant, String secretId) {
        return SystemAuthentications.runAsSystem(this.secrets.deleteSecretById(tenant, secretId), tenant.getId(), this.issuerOrigin)
                .onErrorResume(e -> {
                    log.warn("Secret {} of a platform connection not removed ({})", secretId, e.getClass().getSimpleName());
                    return Mono.empty();
                })
                .then();
    }

    private Mono<Void> remove(Tenant tenant, DataConnection c) {
        return this.connections.deleteConnection(tenant, c)
                .onErrorResume(e -> {
                    log.warn("Platform connection {} not removed ({})", c.getId(), e.getClass().getSimpleName());
                    return Mono.empty();
                })
                .then(c.getSecretId() == null ? Mono.<Void>empty() : deleteSecret(tenant, c.getSecretId()));
    }

    private DataConnection base(String resourceId, String project, String name, String what, String owner) {
        java.time.Instant now = this.instantFactory.now();
        DataConnection c = new DataConnection();
        c.setId(UUID.randomUUID().toString());
        c.setProjectId(project);
        c.setName(StringUtils.defaultIfBlank(StringUtils.left(StringUtils.trimToNull(name), 255), what + " " + resourceId));
        c.setDescription(what + " " + StringUtils.defaultIfBlank(name, resourceId));
        c.setManaged(Boolean.TRUE);
        c.setOwner(owner);
        c.setCreated(now);
        c.setUpdated(now);
        return c;
    }

    private static String lower(String value) {
        return value == null ? null : value.strip().toLowerCase(Locale.ROOT);
    }

    // ── Suppression, read ───────────────────────────────────────────────────────────────────

    @Override
    public Mono<Void> forget(Tenant tenant, ManagedResource kind, String resourceId) {
        return this.connections.findConnectionsByResource(tenant, kind, resourceId)
                .filter(DataConnection::platformManaged)
                .concatMap(c -> remove(tenant, c))
                .then();
    }

    @Override
    public Mono<String> connectionIdOf(Tenant tenant, ManagedResource kind, String resourceId) {
        return this.connections.findConnectionsByResource(tenant, kind, resourceId)
                .filter(DataConnection::platformManaged)
                .next()
                .map(DataConnection::getId);
    }

    // ── Catchup ─────────────────────────────────────────────────────────────────────────────

    @Override
    public Mono<Report> reconcile() {
        TenantRegistryAdapter registry = this.tenants.getIfAvailable();
        if (registry == null) {
            return Mono.just(new Report(0, 0, 0, 0, 0));
        }
        long[] counts = new long[5];
        return registry.findTenants()
                .concatMap(tenant -> resources(tenant)
                        .concatMap(work -> work.get()
                                .doOnNext(r -> counts[r.outcome().ordinal()]++)
                                .onErrorResume(e -> {
                                    counts[4]++;
                                    log.warn("Tenant {}: connection of a managed resource not backfilled ({})", tenant.getId(), e.getClass().getSimpleName());
                                    return Mono.empty();
                                })))
                .then(Mono.fromSupplier(() -> new Report(counts[0], counts[1], counts[2], counts[3], counts[4])));
    }

    private Flux<Supplier<Mono<Result>>> resources(Tenant tenant) {
        DataWarehouseRepositoryAdapter dw = this.dataWarehouses.getIfAvailable();
        StreamRepositoryAdapter st = this.streams.getIfAvailable();
        BucketRepositoryAdapter bu = this.buckets.getIfAvailable();
        Flux<Supplier<Mono<Result>>> warehouses = dw == null ? Flux.empty()
                : dw.findAllDataWarehouses(tenant).map(w -> (Supplier<Mono<Result>>) () -> reconcile(tenant, w));
        Flux<Supplier<Mono<Result>>> flows = st == null ? Flux.empty()
                : st.findAllStreams(tenant).map(s -> (Supplier<Mono<Result>>) () -> reconcile(tenant, s));
        Flux<Supplier<Mono<Result>>> stores = bu == null ? Flux.empty()
                : bu.findBucketsWithUserScope(tenant).map(b -> (Supplier<Mono<Result>>) () -> reconcile(tenant, b));
        DataStoreRepositoryAdapter ds = this.dataStores;
        Flux<Supplier<Mono<Result>>> storeSupplies = ds == null ? Flux.empty()
                : ds.findDataStores(tenant).map(d -> (Supplier<Mono<Result>>) () -> reconcile(tenant, d));
        return Flux.concat(warehouses, flows, stores, storeSupplies)
                .onErrorResume(e -> {
                    log.warn("Tenant {}: managed resources unreadable, partial backfill ({})", tenant.getId(), e.getClass().getSimpleName());
                    return Flux.empty();
                });
    }
}
