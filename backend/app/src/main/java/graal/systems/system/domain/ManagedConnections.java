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
 * « Toute création de bucket, de flux, d'entrepôt… crée une connexion et y est liée » (retour de Vincent du
 * 2026-11-04, ADR 0108). Pour chaque ressource de données GÉRÉE par graal et rattachée à un projet
 * ({@code graal.systems/project}) : UNE connexion de la plateforme ({@code managed}) dans ce projet, qui désigne la
 * ressource ({@code data_warehouse_id}, {@code stream_id}, {@code bucket_id}) — et la ressource rend son
 * {@code connection_id}.
 *
 * <ul>
 *   <li><b>Base gérée</b> (PostgreSQL, MySQL, MariaDB) : le compte en LECTURE SEULE que graal a créé ({@code graal_ro}),
 *       son mot de passe recopié dans un secret de la connexion, scellé par le coffre (ADR 0015) et lié au projet et à la
 *       destination ({@code lowcode-host}) comme tout secret de connexion. Le superutilisateur ne sort jamais du
 *       namespace du client. Aucune valeur n'est rendue, ni journalisée : la réponse ne porte que {@code secret_id}.</li>
 *   <li><b>Trino dédié, Starburst</b> : type {@code trino}, même compte en lecture seule, même règle de secret.</li>
 *   <li><b>Flux géré</b> (Kafka, Pulsar) : types {@code kafka}, {@code pulsar}, l'adresse d'amorçage du Service ; le
 *       moteur n'a pas d'authentification, donc pas de secret.</li>
 *   <li><b>Bucket géré</b> : type {@code s3} et {@code bucket_id} ; le bucket porte ses identifiants (pas de secret).</li>
 *   <li><b>Magasin géré</b> (ADR 0120) : types {@code neo4j|milvus|qdrant|opensearch} et {@code data_store_id}, SANS
 *       secret (revue du 2026-11-14) : les comptes du magasin sont tenus et ne partent que par la liaison d'un run.</li>
 * </ul>
 *
 * <p><b>Sans projet</b> : pas de connexion (une connexion est l'objet d'un projet) ; rattacher la ressource plus tard la
 * crée, la détacher la retire, la changer de projet la déplace. <b>Suppression</b> : la connexion et son secret partent
 * avec la ressource ({@link #forget}). Unicité garantie par la base (index partiels uniques) : deux créations
 * concurrentes ne posent pas deux lignes.</p>
 */
@Slf4j
@Service
public class ManagedConnections implements ManagedConnectionsInputPort {

    /** Le label qui relie le secret d'une connexion de la plateforme à sa connexion. */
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
     * Le type de connexion d'un entrepôt GÉRÉ, ou {@code null} s'il n'est pas géré par graal (externe, schéma du Trino de
     * la plateforme) : la même règle que la politique de destination de l'entrepôt ({@code JdbcDataWarehouseSqlAdapter#policyFor}).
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

    // ── Ce qu'une opération a fait ─────────────────────────────────────────────────────────────

    enum Outcome { CREATED, PRESENT, UNATTACHED, REMOVED }

    record Result(Outcome outcome, DataConnection connection) {
    }

    // ── Entrepôt ───────────────────────────────────────────────────────────────────────────────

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
                // Chiffré depuis un run ; graal-api, lui, épingle TOUJOURS le certificat de l'entrepôt (verify-full).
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
            log.warn("Flux {} : adresse d'amorçage illisible, connexion sans hôte ({})", stream.getId(), e.getClass().getSimpleName());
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

    /** {@code <hôte>:<port>} ou {@code pulsar://<hôte>:<port>} (l'adresse d'amorçage de l'ordonnanceur). */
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

    // ── Magasin (ADR 0120) ─────────────────────────────────────────────────────────────────────

    /** Les magasins (ADR 0120) ; absent des tests qui construisent ce rattrapage à la main. */
    private DataStoreRepositoryAdapter dataStores;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setDataStores(DataStoreRepositoryAdapter dataStores) {
        this.dataStores = dataStores;
    }

    /** Le type de connexion d'un magasin géré : son moteur ({@code neo4j}, {@code milvus}, {@code qdrant}, {@code opensearch}). */
    static String connectionTypeOf(DataStore dataStore) {
        return dataStore == null || dataStore.getEngine() == null || !DataConnection.DATASTORES.contains(dataStore.getEngine())
                ? null : dataStore.getEngine();
    }

    /**
     * Le magasin désigné par {@code data_store_id}, joint à l'hôte et au port de sa PREMIÈRE adresse (REST pour Qdrant),
     * avec son compte (ou sa clé) en LECTURE SEULE recopié dans un secret de la connexion ; le compte d'écriture n'y va
     * jamais (il reste un secret TENU, ADR 0120).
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
        // Revue de sécurité du 2026-11-14 : AUCUN secret. Recopié ici, le compte de lecture (et pour Neo4j Community le
        // superutilisateur) s'ouvrait par /secret/read seul ; les comptes du magasin sont tenus, remis aux runs par
        // DataStoreManager#internalRunAccount sous /datastore/read ou /datastore/edit, et le test comme l'inspection de la
        // connexion passent par graal-api (DataConnectionManager → DataStoreManager).
        }, Mono::empty);
    }

    // ── Le cœur : une ressource, son projet, sa connexion ──────────────────────────────────────

    /**
     * Amène la ressource à « une connexion de la plateforme dans son projet » : celles d'un autre projet partent (la
     * ressource a changé de projet), celle du bon projet reste, sinon elle est créée — avec le secret ouvert par
     * {@code secret} recopié dans un secret de la connexion. Sans projet : toutes partent.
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
                            // Index unique : une autre création (rattrapage, seconde réplique) est passée la première.
                            // Notre secret part, la connexion déjà posée est celle de la ressource.
                            .onErrorResume(e -> Mono.justOrEmpty(companion).flatMap(s -> deleteSecret(tenant, s.getId())).then(
                                    this.connections.findConnectionsByResource(tenant, kind, resourceId)
                                            .filter(x -> x.platformManaged() && c.getProjectId().equals(x.getProjectId()))
                                            .next()
                                            .map(x -> new Result(Outcome.PRESENT, x))
                                            .switchIfEmpty(Mono.error(e))));
                });
    }

    /** Le secret de la connexion : la valeur de la ressource, recopiée et scellée, liée au projet et à la destination. */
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
                    log.warn("Secret {} d'une connexion de la plateforme non retiré ({})", secretId, e.getClass().getSimpleName());
                    return Mono.empty();
                })
                .then();
    }

    private Mono<Void> remove(Tenant tenant, DataConnection c) {
        return this.connections.deleteConnection(tenant, c)
                .onErrorResume(e -> {
                    log.warn("Connexion {} de la plateforme non retirée ({})", c.getId(), e.getClass().getSimpleName());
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

    // ── Suppression, lecture ───────────────────────────────────────────────────────────────────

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

    // ── Rattrapage ─────────────────────────────────────────────────────────────────────────────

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
                                    log.warn("Locataire {} : connexion d'une ressource gérée non rattrapée ({})", tenant.getId(), e.getClass().getSimpleName());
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
        Flux<Supplier<Mono<Result>>> magasins = ds == null ? Flux.empty()
                : ds.findDataStores(tenant).map(d -> (Supplier<Mono<Result>>) () -> reconcile(tenant, d));
        return Flux.concat(warehouses, flows, stores, magasins)
                .onErrorResume(e -> {
                    log.warn("Locataire {} : ressources gérées illisibles, rattrapage partiel ({})", tenant.getId(), e.getClass().getSimpleName());
                    return Flux.empty();
                });
    }
}
