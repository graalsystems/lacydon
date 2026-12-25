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
import graal.systems.core.reactive.Blocking;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import graal.systems.system.*;
import graal.systems.system.adapter.ConnectionProbeAdapter;
import graal.systems.system.adapter.DataConnectionRepositoryAdapter;
import graal.systems.system.port.BucketManagerInputPort;
import graal.systems.system.port.ConnectionTestRunInputPort;
import graal.systems.system.port.DataConnectionManagerInputPort;
import graal.systems.system.port.SecretManagerInputPort;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

/**
 * The data connections of a project (lot L07, 2026-10-10, ADR 0071): CRUD, test and inspection
 * (F1.8: schema and preview at creation).
 *
 * <h2>Permissions</h2>
 * <ul>
 *   <li>list, read: {@code /project/read} on the project;</li>
 *   <li>create, modify, delete, TEST, INSPECT: {@code /project/edit} — testing opens the
 *       secret and reads data from the source;</li>
 *   <li>designating a secret: additionally {@code /secret/read} on that secret, and the secret must be BOUND
 *       to the project ({@code graal.systems/project}) and to the destination ({@code lowcode-host} =
 *       {@code host:port}) — the rule of low-code secrets (57b6b1a7): a password never goes
 *       anywhere else than where its author declared it. A bucket secret is refused;</li>
 *   <li>an S3 connection designates a bucket: it must be readable ({@code /bucket/read}).</li>
 * </ul>
 * <p>The body is read AFTER the permission ({@code RightBeforeValidationTest}).</p>
 */
@Slf4j
@Service
public class DataConnectionManager implements DataConnectionManagerInputPort {

    static final int DEFAULT_LIMIT = 20;
    /** ADR 0114, lot K4: the cut-off features of a kerberized connection since graal-api no longer speaks Kerberos. */
    static final String KERBEROS_INSPECT = "connection.kerberos.inspect";
    static final String KERBEROS_CATALOG = "connection.kerberos.catalog";
    /**
     * ADR 0114, K2: the test of a connection with {@code kerberos_identity_id}, plugged into the K4 probe with the
     * K2 resources.
     */
    static final String KERBEROS_IDENTITY_TEST = "connection.kerberos-identity.test";

    /** A connection that speaks Kerberos, whatever the form (principal, managed KDC, K2 identity). */
    private static boolean kerberized(DataConnection c) {
        return c.kerberos() || c.managedKerberos() || c.getKerberosIdentityId() != null && !c.getKerberosIdentityId().isBlank();
    }
    static final int MAX_LIMIT = 100;
    /**
     * Rows a preview can skip ({@code offset}): the probe reads {@code offset + limit} rows, never more than this
     * cap.
     */
    static final int MAX_OFFSET = 1000;
    /** Beyond it, a bucket file is not downloaded for a preview. */
    static final long MAX_PREVIEW_BYTES = 32L * 1024 * 1024;

    private final DataConnectionRepositoryAdapter repository;
    private final List<ConnectionProbeAdapter> probes;
    private final SecretManagerInputPort secretManagerInputPort;
    private final BucketManagerInputPort bucketManagerInputPort;
    private final RbacService rbacService;
    private final InstantFactory instantFactory;

    @Setter
    @Value("${keycloak.issuers:}")
    private String issuerOrigin;

    public DataConnectionManager(DataConnectionRepositoryAdapter repository, List<ConnectionProbeAdapter> probes,
                                 SecretManagerInputPort secretManagerInputPort, BucketManagerInputPort bucketManagerInputPort,
                                 RbacService rbacService, InstantFactory instantFactory) {
        this.repository = repository;
        this.probes = probes;
        this.secretManagerInputPort = secretManagerInputPort;
        this.bucketManagerInputPort = bucketManagerInputPort;
        this.rbacService = rbacService;
        this.instantFactory = instantFactory;
    }

    private Scope read(Project project) {
        return Scope.of(CommonActions.PROJECT, project.getId(), CommonActions.PROJECT_READ);
    }

    private Scope edit(Project project) {
        return Scope.of(CommonActions.PROJECT, project.getId(), CommonActions.PROJECT_EDIT);
    }

    @Override
    public Flux<DataConnection> findConnections(Tenant tenant, Project project) {
        return this.rbacService.doIfPermission(tenant, read(project), this.repository.findConnections(tenant, project.getId()));
    }

    @Override
    public Mono<DataConnection> findConnectionById(Tenant tenant, Project project, String id) {
        return this.rbacService.doIfPermission(tenant, read(project), this.repository.findConnectionById(tenant, project.getId(), id));
    }

    @Override
    public Flux<DataConnection> internalFindConnections(Tenant tenant, String projectId) {
        return this.repository.findConnections(tenant, projectId).collectList().flatMapMany(all -> {
            if (all.stream().noneMatch(c -> c.kerberos() || c.managedKerberos() || c.designatesKerberosIdentity())) {
                return Flux.fromIterable(all);
            }
            return kerberosContext(tenant, all)
                    .flatMapMany(context -> Flux.fromIterable(all).map(c -> project(c, projectId, context)));
        });
    }

    /**
     * What the Kerberos projection of a run reads, ONCE per read: the tenant's managed KDC (located), its
     * declared realms, and the identities its connections designate (by id in the tenant; the project is checked
     * by {@link #project}). Without a managed KDC or identity repository (tests that build this manager by
     * hand): empty — a connection that depends on it stays unprojected and the run is refused, naming it.
     */
    record KerberosContext(java.util.Optional<graal.systems.system.ManagedKdc> kdc, java.util.Map<String, KerberosRealm> realmsById,
                           java.util.Map<String, KerberosIdentity> identities) {

        /** A realm by its NAME: declared, or that of the managed KDC (read-only projection). */
        java.util.Optional<KerberosRealm> realmNamed(String name) {
            if (name == null) {
                return java.util.Optional.empty();
            }
            java.util.Optional<KerberosRealm> declared = this.realmsById.values().stream().filter(r -> name.equals(r.getName())).findFirst();
            if (declared.isPresent()) {
                return declared;
            }
            return this.kdc.filter(k -> name.equals(k.getRealm()) && k.kdcAddress() != null).map(KerberosIdentityManager::projection);
        }
    }

    private Mono<KerberosContext> kerberosContext(Tenant tenant, List<DataConnection> all) {
        graal.systems.system.port.ManagedKdcManagerInputPort kdcs = this.managedKdcs == null ? null : this.managedKdcs.getIfAvailable();
        Mono<java.util.Optional<graal.systems.system.ManagedKdc>> kdc = kdcs == null ? Mono.just(java.util.Optional.empty())
                : kdcs.locate(tenant).map(java.util.Optional::of).defaultIfEmpty(java.util.Optional.empty());
        graal.systems.system.adapter.KerberosIdentityRepositoryAdapter repository = this.kerberosIdentities;
        Mono<java.util.Map<String, KerberosRealm>> realms = repository == null ? Mono.just(java.util.Map.of())
                : repository.findRealms(tenant.getId()).collectMap(KerberosRealm::getId);
        java.util.Set<String> ids = new java.util.LinkedHashSet<>();
        all.stream().filter(DataConnection::designatesKerberosIdentity).forEach(c -> ids.add(c.getKerberosIdentityId()));
        Mono<java.util.Map<String, KerberosIdentity>> identities = repository == null || ids.isEmpty() ? Mono.just(java.util.Map.of())
                : Flux.fromIterable(ids).concatMap(id -> repository.findIdentityInTenant(tenant.getId(), id)).collectMap(KerberosIdentity::getId);
        return Mono.zip(kdc, realms, identities).map(t -> new KerberosContext(t.getT1(), t.getT2(), t.getT3()));
    }

    /**
     * ADR 0114, lot K2 (PR 3): a kerberized connection read for a RUN becomes in memory a kerberized connection
     * like the previous ones — principal and KDC set — and carries its {@link KerberosProjection}: the EXPLICIT
     * identity ({@code kerberos_identity_id}: principal of the identity, KDC of its declared realm, or
     * {@code run/<project>} of the managed KDC) or IMPLICIT one ({@code kerberos_principal},
     * {@code kerberos_managed}: lot KG1, {@link #withManagedIdentity}), and the realms of its service
     * principals. The secret is NOT set ({@code secret_id} stays empty for an explicit identity): it is only
     * opened at launch under the job identity. An identity not found, of another project or of a realm without a
     * KDC, or delegation tokens (K3b) cited by a connection that is not {@code hdfs}: left as is (unprojected),
     * and the run is refused ({@code RunConnections#select}). Nothing is written.
     */
    static DataConnection project(DataConnection c, String projectId, KerberosContext context) {
        if (c.designatesKerberosIdentity()) {
            KerberosIdentity identity = context.identities().get(c.getKerberosIdentityId());
            if (identity == null || projectId == null || !projectId.equals(identity.getProjectId())) {
                return c;
            }
            DataConnection m = copy(c);
            KerberosRealm realm;
            if (KerberosIdentity.MANAGED.equals(identity.getSource())) {
                m.setKerberosManaged(Boolean.TRUE);
                graal.systems.system.ManagedKdc kdc = context.kdc().orElse(null);
                m = withManagedIdentity(m, projectId, kdc);
                if (!m.kerberos()) {
                    // Without a managed KDC: kerberos_managed with no principal, which KerberosConnections refuses
                    // (KERBEROS_KDC_NOT_FOUND).
                    return m;
                }
                realm = KerberosIdentityManager.projection(kdc);
            } else if (KerberosIdentity.KEYTAB.equals(identity.getSource()) || KerberosIdentity.PASSWORD.equals(identity.getSource())) {
                realm = identity.getRealmId() == null ? null : context.realmsById().get(identity.getRealmId());
                if (realm == null || realm.getKdcs() == null || realm.getKdcs().isEmpty() || identity.getPrincipal() == null) {
                    return c;
                }
                m.setKerberosPrincipal(identity.getPrincipal());
                m.setKerberosKdcs(List.copyOf(realm.getKdcs()));
            } else if (KerberosIdentity.CLUSTER_SECRET.equals(identity.getSource())) {
                // ADR 0114, lot K3: the Secret of the customer's cluster, never read here. Delegation tokens (K3b): `hdfs`
                // only, and NO KDC (no kinit, no krb5.conf, no egress to a KDC); keytab: the KDCs of the realm.
                boolean tokens = KerberosIdentity.CONTENT_DELEGATION_TOKEN.equals(identity.getContent());
                realm = identity.getRealmId() == null ? null : context.realmsById().get(identity.getRealmId());
                if (realm == null || identity.getPrincipal() == null || identity.getInfrastructureId() == null
                        || identity.getSecretName() == null || identity.getSecretKey() == null
                        || (tokens ? !DataConnection.HDFS.equals(c.getType()) : realm.getKdcs() == null || realm.getKdcs().isEmpty())) {
                    return c;
                }
                m.setKerberosPrincipal(identity.getPrincipal());
                m.setKerberosKdcs(tokens ? List.of() : List.copyOf(realm.getKdcs()));
            } else {
                return c;
            }
            KerberosIdentity seen = new KerberosIdentity();
            org.springframework.beans.BeanUtils.copyProperties(identity, seen);
            seen.setPrincipal(m.getKerberosPrincipal());
            // Delegation tokens (K3b): no service realm either — no egress to a KDC.
            boolean tokens = KerberosIdentity.CLUSTER_SECRET.equals(identity.getSource())
                    && KerberosIdentity.CONTENT_DELEGATION_TOKEN.equals(identity.getContent());
            m.setKerberosProjection(new KerberosProjection(seen, realm, tokens ? List.of() : serviceRealms(m, realm.getName(), context)));
            return m;
        }
        DataConnection m = c.managedKerberos() ? withManagedIdentity(c, projectId, context.kdc().orElse(null)) : c;
        if (!m.kerberos()) {
            return m;
        }
        if (m == c) {
            m = copy(c);
        }
        m.setKerberosProjection(new KerberosProjection(null, null, serviceRealms(m, m.kerberosRealm(), context)));
        return m;
    }

    /** The realm of the SERVICE principal of the connection, when it is not that of the identity and it is known. */
    private static List<KerberosRealm> serviceRealms(DataConnection c, String identityRealm, KerberosContext context) {
        String service = c.effectiveServicePrincipal();
        int at = service == null ? -1 : service.lastIndexOf('@');
        String realm = at < 0 ? null : service.substring(at + 1);
        if (realm == null || realm.equals(identityRealm)) {
            return List.of();
        }
        return context.realmNamed(realm).map(List::of).orElse(List.of());
    }

    /**
     * Lot KG1: a {@code kerberos_managed} connection, read for a RUN, becomes in memory a kerberized connection
     * like the others — principal {@code run/<project>@REALM}, KDC {@code <kdc>.<ns>.svc.cluster.local:88} — so
     * that the sources (HDFS, metastore, Spark, egress) read it without knowing. Without a managed KDC: left as
     * is (not kerberized), and {@code KerberosConnections} refuses the run, naming it. Nothing is written.
     */
    static DataConnection withManagedIdentity(DataConnection c, String projectId, graal.systems.system.ManagedKdc kdc) {
        if (!c.managedKerberos() || kdc == null || kdc.getHost() == null || projectId == null) {
            return c;
        }
        DataConnection m = copy(c);
        m.setKerberosPrincipal("run/" + projectId + "@" + kdc.getRealm());
        m.setKerberosKdcs(java.util.List.of(kdc.kdcAddress()));
        return m;
    }

    private org.springframework.beans.factory.ObjectProvider<graal.systems.system.port.ManagedKdcManagerInputPort> managedKdcs;

    /** ADR 0114, lot K2: the Kerberos identities of projects; absent from the tests that build this manager by hand. */
    private graal.systems.system.adapter.KerberosIdentityRepositoryAdapter kerberosIdentities;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setKerberosIdentities(graal.systems.system.adapter.KerberosIdentityRepositoryAdapter kerberosIdentities) {
        this.kerberosIdentities = kerberosIdentities;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setManagedKdcs(org.springframework.beans.factory.ObjectProvider<graal.systems.system.port.ManagedKdcManagerInputPort> managedKdcs) {
        this.managedKdcs = managedKdcs;
    }

    // ── ADR 0108: the managed resources a connection designates ───────────────────────────────

    private graal.systems.system.adapter.DataWarehouseRepositoryAdapter dataWarehouseRepository;
    private graal.systems.system.adapter.StreamRepositoryAdapter streamRepository;
    private org.springframework.beans.factory.ObjectProvider<graal.systems.system.port.DataWarehouseManagerInputPort> dataWarehouses;
    private org.springframework.beans.factory.ObjectProvider<graal.systems.system.port.StreamManagerInputPort> streams;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setManagedResources(graal.systems.system.adapter.DataWarehouseRepositoryAdapter dataWarehouseRepository,
                             graal.systems.system.adapter.StreamRepositoryAdapter streamRepository,
                             org.springframework.beans.factory.ObjectProvider<graal.systems.system.port.DataWarehouseManagerInputPort> dataWarehouses,
                             org.springframework.beans.factory.ObjectProvider<graal.systems.system.port.StreamManagerInputPort> streams) {
        this.dataWarehouseRepository = dataWarehouseRepository;
        this.streamRepository = streamRepository;
        this.dataWarehouses = dataWarehouses;
        this.streams = streams;
    }

    /**
     * The MANAGED warehouse the connection designates (ADR 0108), read in the tenant of the CALL (an id of
     * another tenant does not exist: 400 {@code DATAWAREHOUSE_NOT_FOUND}, like an unknown {@code bucket_id}) and
     * under the caller's permission to READ IT ({@code /datawarehouse/read}): the permission to read the
     * warehouse is the permission to explore it, as for its SQL editor. An external warehouse, or a schema of
     * the platform's Trino, is not managed: 400 — an ordinary connection is what is needed, under the strict
     * rule.
     */
    Mono<DataWarehouse> managedWarehouse(Tenant tenant, String id) {
        if (this.dataWarehouseRepository == null) {
            return Mono.error(new graal.systems.core.FeatureDisabledException("connection.managed-datawarehouse"));
        }
        return this.rbacService.doIfPermission(tenant, CommonActions.DATAWAREHOUSE, id, CommonActions.DATAWAREHOUSE_READ,
                        this.dataWarehouseRepository.findDataWarehouseById(tenant, id))
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.DATAWAREHOUSE_NOT_FOUND.wrapAsException(id)))
                .flatMap(dw -> ManagedConnections.connectionTypeOf(dw) == null
                        ? Mono.error(DataConnections.invalid("data_warehouse_id must designate a data warehouse managed by graal"))
                        : Mono.just(dw));
    }

    /**
     * A database connection that designates a managed warehouse: same engine, and the host and port of the
     * WAREHOUSE (set by the server) replace those of the body; the warehouse database failing a named database.
     */
    private Mono<DataConnection> resolveWarehouse(Tenant tenant, DataConnection c) {
        if (c.managedKerberos()) {
            // Lot KG1: kerberos_managed without a managed KDC of the tenant → explicit 400, before any write.
            graal.systems.system.port.ManagedKdcManagerInputPort kdcs = this.managedKdcs == null ? null : this.managedKdcs.getIfAvailable();
            Mono<Boolean> has = kdcs == null ? Mono.just(false) : kdcs.hasKdc(tenant);
            return has.flatMap(present -> present
                    ? resolveWarehouseOnly(tenant, c)
                    : Mono.error(DataConnections.invalid("kerberos_managed: the tenant has no managed Kerberos KDC (POST /kerberos/kdc)")));
        }
        return resolveWarehouseOnly(tenant, c);
    }

    private Mono<DataConnection> resolveWarehouseOnly(Tenant tenant, DataConnection c) {
        if (c.getDataWarehouseId() == null) {
            return Mono.just(c);
        }
        return managedWarehouse(tenant, c.getDataWarehouseId()).map(dw -> {
            if (!c.getType().equals(ManagedConnections.connectionTypeOf(dw))) {
                throw DataConnections.invalid("data_warehouse_id designates a " + ManagedConnections.connectionTypeOf(dw)
                        + " data warehouse, not a " + c.getType() + " one");
            }
            ExternalDataWarehouseOptions o = (ExternalDataWarehouseOptions) dw.getOptions();
            c.setHost(o.getHost() == null ? null : o.getHost().toLowerCase(Locale.ROOT));
            c.setPort(o.getPort());
            if (c.getDatabase() == null) {
                c.setDatabase(o.getDatabase());
            }
            return c;
        });
    }

    @Override
    public Flux<DataConnection> internalPublishedConnections(Tenant tenant) {
        return this.repository.findPublishedConnections(tenant);
    }

    @Override
    public Mono<List<graal.systems.core.catalog.EngineTable>> internalHarvest(Tenant tenant, String projectId, String connectionId, int max) {
        return this.repository.findConnectionById(tenant, projectId, connectionId)
                .filter(c -> Boolean.TRUE.equals(c.getCatalogSync()))
                .flatMap(c -> {
                    if (kerberized(c)) {
                        // ADR 0114, lot K4: no more Kerberos session in graal-api, hence no more harvest of a
                        // kerberized metastore from graal-api (the catalog goes through a run: to be done).
                        return Mono.error(new graal.systems.core.FeatureDisabledException(KERBEROS_CATALOG));
                    }
                    graal.systems.system.adapter.CatalogHarvestAdapter harvester = this.probes.stream()
                            .filter(p -> p instanceof graal.systems.system.adapter.CatalogHarvestAdapter h && h.supports(c.getType()))
                            .map(graal.systems.system.adapter.CatalogHarvestAdapter.class::cast)
                            .findFirst()
                            .orElseThrow(() -> new graal.systems.core.FeatureDisabledException("connection." + c.getType() + ".catalog"));
                    Project project = new Project();
                    project.setId(c.getProjectId());
                    // The secret binding (project, destination, keytab label) is rechecked, as for a test.
                    return openSecret(tenant, project, c)
                            .flatMap(secret -> Blocking.call(() -> harvester.harvest(c, secret.orElse(null), max)));
                });
    }

    @Override
    public Mono<DataConnection> createConnection(Tenant tenant, Project project, Mono<DataConnection> body) {
        return this.rbacService.doIfPermission(tenant, edit(project), Mono.defer(() -> body
                .switchIfEmpty(Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("body")))
                .map(c -> DataConnections.validate(c, this.databaseKinds))
                .flatMap(c -> publication(tenant, null, c))
                .flatMap(c -> resolveWarehouse(tenant, c))
                .flatMap(c -> checkReferences(tenant, project, c))
                .flatMap(c -> currentUser().defaultIfEmpty("").map(user -> {
                    Instant now = this.instantFactory.now();
                    c.setId(UUID.randomUUID().toString());
                    c.setProjectId(project.getId());
                    c.setOwner(user.isEmpty() ? null : user);
                    c.setCreated(now);
                    c.setUpdated(now);
                    return c;
                }))
                .flatMap(c -> this.repository.createConnection(tenant, c))));
    }

    @Override
    public Mono<DataConnection> updateConnection(Tenant tenant, Project project, String id, Function<DataConnection, Mono<DataConnection>> patch) {
        return this.rbacService.doIfPermission(tenant, edit(project), Mono.defer(() -> this.repository.findConnectionById(tenant, project.getId(), id)
                .flatMap(old -> patch.apply(copy(old))
                        .flatMap(c -> old.platformManaged()
                                // ADR 0108: the platform connection only changes in name, description,
                                // schema and path; host, port, user, secret and resource are the server's.
                                ? Mono.fromCallable(() -> DataConnections.managedEdit(old, c, this.instantFactory.now()))
                                .flatMap(m -> this.repository.updateConnection(tenant, m))
                                : Mono.fromCallable(() -> DataConnections.validate(c, this.databaseKinds))
                                .flatMap(v -> resolveWarehouse(tenant, v))
                                .flatMap(v -> updateOrdinary(tenant, project, old, v))))));
    }

    private Mono<DataConnection> updateOrdinary(Tenant tenant, Project project, DataConnection old, DataConnection patched) {
        return Mono.just(patched)
                        .flatMap(c -> {
                            // Identity, attachment and history are not patched.
                            c.setId(old.getId());
                            c.setProjectId(old.getProjectId());
                            c.setOwner(old.getOwner());
                            c.setCreated(old.getCreated());
                            c.setUpdated(this.instantFactory.now());
                            // A new SFTP destination does not inherit the fingerprint of the old one.
                            if (DataConnection.SFTP.equals(c.getType()) && !java.util.Objects.equals(c.destination(), old.destination())
                                    && java.util.Objects.equals(c.getHostKey(), old.getHostKey())) {
                                c.setHostKey(null);
                            }
                            return publication(tenant, old, c).flatMap(x -> checkReferences(tenant, project, x));
                        })
                        .flatMap(c -> this.repository.updateConnection(tenant, c));
    }

    /**
     * ADR 0108: the PLATFORM connection goes with its resource; as long as the resource exists, deleting it by
     * hand is refused (400) — it would come back at the next catch-up, and the resource would lose its
     * connection. A resource already gone (row left orphaned): the deletion goes through.
     */
    @Override
    public Mono<DataConnection> deleteConnection(Tenant tenant, Project project, String id) {
        return this.rbacService.doIfPermission(tenant, edit(project), Mono.defer(() -> this.repository.findConnectionById(tenant, project.getId(), id)
                .flatMap(c -> (c.platformManaged() ? resourceExists(tenant, c) : Mono.just(false))
                        .flatMap(exists -> exists
                                ? Mono.<DataConnection>error(DataConnections.invalid(
                                "this connection is managed by graal for its resource: it is deleted with the resource"))
                                : this.repository.deleteConnection(tenant, c).thenReturn(c)))));
    }

    /**
     * The managed resource the connection designates still exists (read without permission: it is a guard, nothing
     * is returned).
     */
    private Mono<Boolean> resourceExists(Tenant tenant, DataConnection c) {
        if (c.getDataWarehouseId() != null && this.dataWarehouseRepository != null) {
            return this.dataWarehouseRepository.findDataWarehouseById(tenant, c.getDataWarehouseId()).hasElement();
        }
        if (c.getStreamId() != null && this.streamRepository != null) {
            return this.streamRepository.findStreamById(tenant, c.getStreamId()).hasElement();
        }
        if (DataConnection.S3.equals(c.getType()) && c.getBucketId() != null) {
            return SystemAuthentications.runAsSystem(this.bucketManagerInputPort.findBucketByBucketId(tenant, c.getBucketId()), tenant.getId(), this.issuerOrigin)
                    .hasElement()
                    .onErrorReturn(false);
        }
        return Mono.just(false);
    }

    @Override
    public Mono<ConnectionTestResult> testConnection(Tenant tenant, Project project, String id, String infrastructureId) {
        return this.rbacService.doIfPermission(tenant, edit(project), Mono.defer(() -> this.repository.findConnectionById(tenant, project.getId(), id)
                .flatMap(c -> {
                    if (c.designatesKerberosIdentity()) {
                        // ADR 0114, K2 (PR 3): a connection that designates a Kerberos IDENTITY goes through the ephemeral run
                        // probe (K4), the identity projected as for a run — never a test with simple authentication.
                        return testIdentity(tenant, project, c, infrastructureId);
                    }
                    if (graal.systems.system.ConnectionTestRuns.kerberos(c)) {
                        // ADR 0114, lot K4: graal-api no longer speaks Kerberos; the test is an ephemeral run that carries the
                        // connection's ticket (vault keytab or managed KDC) and performs the minimal action of the type.
                        return testKerberized(tenant, project, c, infrastructureId);
                    }
                    if (DataConnection.S3.equals(c.getType())) {
                        return testBucket(tenant, c);
                    }
                    if (c.getStreamId() != null) {
                        return testStream(tenant, c);
                    }
                    if (c.getDataStoreId() != null) {
                        return testDataStore(tenant, c);
                    }
                    if (c.getDataWarehouseId() != null) {
                        // ADR 0108: the tenant's MANAGED warehouse, read back under the caller's permission at EVERY test.
                        return managedWarehouse(tenant, c.getDataWarehouseId()).flatMap(dw -> DataConnection.TRINO.equals(c.getType())
                                ? testSqlEngine(tenant, dw)
                                : openSecret(tenant, project, c).flatMap(secret -> {
                            ConnectionProbeAdapter probe = probe(c);
                            return Blocking.call(() -> probe.test(c, secret.orElse(null), dw));
                        }));
                    }
                    ConnectionProbeAdapter probe = probe(c);
                    ConnectionTestRunInputPort inRun = this.connectionTestRuns;
                    if (DataConnection.HTTP.equals(c.getType()) && inRun != null && inRun.enabled()) {
                        // ADR 0071, addendum of 2026-11-04: graal-api has no generic Internet egress, the test
                        // goes through a run in graal-run. The destination guard first, like the direct probe.
                        return Blocking.call(() -> {
                                    probe.checkDestination(c);
                                    return Boolean.TRUE;
                                })
                                .then(openSecret(tenant, project, c))
                                .flatMap(secret -> probeCredential(c, secret.orElse(null)))
                                .flatMap(secret -> inRun.test(tenant, project, c, secret.orElse(null), infrastructureId));
                    }
                    return openSecret(tenant, project, c)
                            .flatMap(secret -> Blocking.call(() -> probe.test(c, secret.orElse(null))));
                })));
    }

    /**
     * ADR 0114, lot K4: the test of a kerberized connection, ALWAYS through a run
     * ({@code ConnectionTestRunInputPort}, whatever {@code test-in-run.enabled}, which only governs
     * {@code http}). Vault keytab: opened here under the rules of a test (caller's permission, binding to the
     * project and destination, keytab label), it only goes to the run Secret, read by the {@code kinit} init
     * container alone. Managed KDC: the run's {@code run/<project>} identity, as for an ordinary run (no keytab
     * here: the scheduler computes it). Neither destination nor KDC is reached by graal-api: the run's egress is
     * that of a run citing the connection ({@code RunConnections}).
     */
    private Mono<ConnectionTestResult> testKerberized(Tenant tenant, Project project, DataConnection c, String infrastructureId) {
        ConnectionTestRunInputPort inRun = this.connectionTestRuns;
        if (inRun == null) {
            return Mono.error(new graal.systems.core.FeatureDisabledException("connection.kerberos.test"));
        }
        if (c.managedKerberos()) {
            graal.systems.system.port.ManagedKdcManagerInputPort kdcs = this.managedKdcs == null ? null : this.managedKdcs.getIfAvailable();
            if (kdcs == null) {
                return Mono.error(new graal.systems.core.FeatureDisabledException("kerberos.kdc"));
            }
            return kdcs.locate(tenant)
                    .map(kdc -> withManagedIdentity(c, project.getId(), kdc))
                    .filter(DataConnection::kerberos)
                    .switchIfEmpty(Mono.error(() -> StandardErrorCodes.KERBEROS_KDC_NOT_FOUND.wrapAsException()))
                    .flatMap(identified -> inRun.test(tenant, project, identified, null, infrastructureId));
        }
        if (c.getSecretId() == null) {
            return Mono.error(StandardErrorCodes.CONNECTION_SECRET.wrapAsException(
                    "a Kerberos connection is tested with its keytab: secret_id is missing"));
        }
        return openSecret(tenant, project, c)
                .flatMap(keytab -> inRun.test(tenant, project, c, keytab.orElse(null), infrastructureId));
    }

    /**
     * ADR 0114, lot K2 (PR 3): the test of a connection that designates a Kerberos identity, by the lot K4
     * ephemeral run with the identity PROJECTED as for a run ({@link #project}). Managed KDC:
     * {@code run/<project>}, no key here. Keytab or password: the identity's secret opened under the CALLER's
     * permission (the test job has no identity, rule 9 of {@code backend/CLAUDE.md}) — {@code /secret/read},
     * bound to the project, label of ITS source and of its realm ({@code KerberosIdentityManager#labelProblem})
     * — handed as is (base64) to the run Secret alone.
     */
    private Mono<ConnectionTestResult> testIdentity(Tenant tenant, Project project, DataConnection c, String infrastructureId) {
        ConnectionTestRunInputPort inRun = this.connectionTestRuns;
        if (inRun == null) {
            return Mono.error(new graal.systems.core.FeatureDisabledException(KERBEROS_IDENTITY_TEST));
        }
        return internalFindConnections(tenant, project.getId())
                .filter(x -> c.getId().equals(x.getId()))
                .next()
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.CONNECTION_NOT_FOUND.wrapAsException(c.getId())))
                .flatMap(projected -> {
                    KerberosProjection projection = projected.getKerberosProjection();
                    if (projected.managedKerberos() && !projected.kerberos()) {
                        return Mono.error(StandardErrorCodes.KERBEROS_KDC_NOT_FOUND.wrapAsException());
                    }
                    if (projection == null || !projection.explicit()) {
                        return Mono.error(DataConnections.invalid("kerberos_identity_id designates no Kerberos identity of the project"
                                + " that a run can use (keytab, password, cluster-secret or managed)"));
                    }
                    if (KerberosIdentity.MANAGED.equals(projection.source())) {
                        return inRun.test(tenant, project, projected, null, infrastructureId);
                    }
                    if (projection.clusterSecret()) {
                        // ADR 0114, lot K3: no key here (graal never reads the Secret); the test run leaves on
                        // the identity's infrastructure, the only one able to mount this Secret (another: 400 at launch).
                        String where = infrastructureId == null || infrastructureId.isBlank()
                                ? projection.identity().getInfrastructureId() : infrastructureId;
                        return inRun.test(tenant, project, projected, null, where);
                    }
                    KerberosIdentity identity = projection.identity();
                    String secretId = identity.getSecretId();
                    return this.rbacService.doIfPermission(tenant, Scope.of(CommonActions.SECRET, secretId, CommonActions.SECRET_READ),
                                    Mono.defer(() -> systemSecret(tenant, secretId)))
                            .flatMap(secret -> {
                                String problem = KerberosIdentityManager.labelProblem(secret, project, identity.getSource(), projection.realm().getName());
                                if (problem != null || secret.getData() == null || secret.getData().isBlank()) {
                                    return Mono.error(StandardErrorCodes.CONNECTION_SECRET.wrapAsException("secret " + secretId
                                            + (problem != null ? " " + problem : " has no value")));
                                }
                                return inRun.test(tenant, project, projected, secret.getData(), infrastructureId);
                            });
                });
    }

    /**
     * What the probe in a run receives in the run Secret (ADR 0112): for an OAuth mode, the client proof — the
     * client secret, or the assertion that graal-api signs here with the service account key, which therefore
     * never goes into the run; otherwise the secret as is. An unreadable key: explicit 400
     * {@code CONNECTION_SECRET}, without value.
     */
    private Mono<java.util.Optional<String>> probeCredential(DataConnection c, String secret) {
        if (!c.oauth() || secret == null) {
            return Mono.just(java.util.Optional.ofNullable(secret));
        }
        try {
            return Mono.just(java.util.Optional.of(graal.systems.system.OAuthTokens.credential(c, secret, this.instantFactory.now())));
        } catch (graal.systems.system.OAuthTokens.InvalidCredentialException e) {
            return Mono.error(StandardErrorCodes.CONNECTION_SECRET.wrapAsException("secret " + c.getSecretId() + ": " + e.getMessage()));
        }
    }

    /**
     * The test of an {@code http} connection by a run (ADR 0071, addendum of 2026-11-04); absent or switched off
     * ({@code graal.connections.test-in-run.enabled}): direct call from graal-api (k3d, on premises). By setter
     * (optional: tests build this manager by hand).
     */
    private ConnectionTestRunInputPort connectionTestRuns;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setConnectionTestRuns(ConnectionTestRunInputPort connectionTestRuns) {
        this.connectionTestRuns = connectionTestRuns;
    }

    // ── Dedicated Trino, Starburst, streams: through the path of THEIR resource (ADR 0108) ─────────────

    private static final java.util.regex.Pattern IDENT = java.util.regex.Pattern.compile("^[A-Za-z_][A-Za-z0-9_$]{0,127}$");

    /**
     * A dedicated Trino or a Starburst: the query goes through the warehouse (policy, pinned certificate, read
     * permission).
     */
    private Mono<DataWarehouseQueryResult> sqlEngineQuery(Tenant tenant, DataWarehouse dw, String sql, int limit) {
        graal.systems.system.port.DataWarehouseManagerInputPort port = this.dataWarehouses == null ? null : this.dataWarehouses.getIfAvailable();
        if (port == null) {
            return Mono.error(new graal.systems.core.FeatureDisabledException("connection.trino"));
        }
        DataWarehouseQuery query = new DataWarehouseQuery();
        query.setSql(sql);
        query.setLimit(limit);
        query.setPage(0);
        return port.queryDataWarehouse(tenant, dw, query);
    }

    /** What a test of connection reports as "not connected" instead of failing itself. */
    private static final java.util.Set<String> NOT_CONNECTED =
            java.util.Set.of("DATAWAREHOUSE_UNAVAILABLE", "DATAWAREHOUSE_QUERY_FAILED", "DATAWAREHOUSE_STOPPED");

    private Mono<ConnectionTestResult> testSqlEngine(Tenant tenant, DataWarehouse dw) {
        long start = System.nanoTime();
        return sqlEngineQuery(tenant, dw, "SHOW TABLES", 1)
                .map(r -> {
                    ConnectionTestResult result = new ConnectionTestResult();
                    result.setOk(true);
                    result.setServer("trino");
                    result.setMessage("connected");
                    result.setLatencyMs((System.nanoTime() - start) / 1_000_000);
                    return result;
                })
                .onErrorResume(e -> e instanceof graal.systems.core.InternalException ie && ie.getError() != null
                        && !(e instanceof graal.systems.core.ServiceUnavailableException)
                        && NOT_CONNECTED.contains(ie.getError().getCode()), e -> {
                    ConnectionTestResult result = new ConnectionTestResult();
                    result.setOk(false);
                    result.setMessage("DATAWAREHOUSE_STOPPED".equals(((graal.systems.core.InternalException) e).getError().getCode())
                            ? "the data warehouse is stopped: start it, then test again"
                            : "connection failed (unreachable, stopped, or refused)");
                    result.setLatencyMs((System.nanoTime() - start) / 1_000_000);
                    return Mono.just(result);
                });
    }

    private Mono<ConnectionInspection> inspectSqlEngine(Tenant tenant, DataWarehouse dw, String object, int limit) {
        long start = System.nanoTime();
        if (object == null) {
            return sqlEngineQuery(tenant, dw, "SHOW TABLES", 1000).map(r -> {
                ConnectionInspection inspection = new ConnectionInspection();
                r.getRows().forEach(row -> inspection.getObjects().add(new ConnectionInspection.Entry(String.valueOf(row.get(0)), "table", null)));
                inspection.setTruncated(r.isTruncated());
                inspection.setElapsedMs((System.nanoTime() - start) / 1_000_000);
                return inspection;
            });
        }
        String[] parts = object.split("\\.");
        if (parts.length > 2 || java.util.Arrays.stream(parts).anyMatch(p -> !IDENT.matcher(p).matches())) {
            return Mono.error(DataConnections.invalid("object must be <table> or <schema>.<table>, each part matching " + IDENT.pattern()));
        }
        // Each part validated then quoted: no user text arrives as is in the SQL.
        String from = String.join(".", java.util.Arrays.stream(parts).map(p -> "\"" + p + "\"").toList());
        return sqlEngineQuery(tenant, dw, "SELECT * FROM " + from, limit).map(r -> {
            ConnectionInspection inspection = new ConnectionInspection();
            inspection.setObject(object);
            r.getColumns().forEach(col -> inspection.getColumns().add(new ConnectionInspection.Column(col.getName(), col.getType(), null)));
            inspection.getRows().addAll(r.getRows());
            inspection.setTruncated(r.isTruncated());
            inspection.setElapsedMs((System.nanoTime() - start) / 1_000_000);
            return inspection;
        });
    }

    /**
     * The {@code managed} connection of a stream serves the same explorer as the stream (ADR 0108): without an
     * object, its topics; with one, a topic, its partitions and its last messages (columns partition, offset,
     * timestamp, key, value).
     */
    private Mono<ConnectionInspection> inspectStream(Tenant tenant, DataConnection c, String object, int limit) {
        long start = System.nanoTime();
        graal.systems.system.port.StreamManagerInputPort port = this.streams == null ? null : this.streams.getIfAvailable();
        if (port == null) {
            return Mono.error(new graal.systems.core.FeatureDisabledException("connection." + c.getType() + ".inspect"));
        }
        StreamInspectRequest request = new StreamInspectRequest();
        request.setTopic(object);
        request.setLimit(Math.min(limit, StreamInspection.MAX_LIMIT));
        return port.inspectStream(tenant, c.getStreamId(), Mono.just(request))
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.STREAM_NOT_FOUND.wrapAsException(c.getStreamId())))
                .map(s -> {
                    ConnectionInspection out = new ConnectionInspection();
                    out.setObject(object);
                    out.setFormat(s.getEngine());
                    out.setTruncated(s.isTruncated());
                    out.setElapsedMs((System.nanoTime() - start) / 1_000_000);
                    if (object == null) {
                        s.getTopics().forEach(t -> out.getObjects().add(new ConnectionInspection.Entry(t.getName(), "topic", null)));
                        return out;
                    }
                    out.getColumns().addAll(List.of(
                            new ConnectionInspection.Column("partition", "int", false),
                            new ConnectionInspection.Column("offset", "long", true),
                            new ConnectionInspection.Column("timestamp", "timestamp", true),
                            new ConnectionInspection.Column("key", "string", true),
                            new ConnectionInspection.Column("value", "string", true)));
                    s.getMessages().forEach(m -> out.getRows().add(java.util.Arrays.asList(
                            m.getPartition(), m.getOffset(), m.getTimestamp() == null ? null : m.getTimestamp().toString(), m.getKey(), m.getValue())));
                    return out;
                });
    }

    /** ADR 0140: the database kinds of the add-on modules; none in the tests that build this manager by hand. */
    private graal.systems.system.DatabaseKinds databaseKinds = graal.systems.system.DatabaseKinds.NONE;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setDatabaseKinds(graal.systems.system.DatabaseKinds databaseKinds) {
        this.databaseKinds = databaseKinds;
    }

    /** ADR 0120: the managed data stores; absent from the tests that build this manager by hand. */
    private org.springframework.beans.factory.ObjectProvider<graal.systems.system.port.DataStoreManagerInputPort> dataStores;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setDataStores(org.springframework.beans.factory.ObjectProvider<graal.systems.system.port.DataStoreManagerInputPort> dataStores) {
        this.dataStores = dataStores;
    }

    /**
     * A managed data store (ADR 0120): reachable if it is running (state read on its pods, under
     * {@code /datastore/read}).
     */
    private Mono<ConnectionTestResult> testDataStore(Tenant tenant, DataConnection c) {
        long start = System.nanoTime();
        graal.systems.system.port.DataStoreManagerInputPort port = this.dataStores == null ? null : this.dataStores.getIfAvailable();
        if (port == null) {
            return Mono.error(new graal.systems.core.FeatureDisabledException("connection." + c.getType()));
        }
        return port.findDataStoreById(tenant, c.getDataStoreId())
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.DATASTORE_NOT_FOUND.wrapAsException(c.getDataStoreId())))
                .map(store -> {
                    ConnectionTestResult r = new ConnectionTestResult();
                    r.setOk(graal.systems.system.DataStore.RUNNING.equals(store.getStatus()));
                    r.setServer(c.getType());
                    r.setMessage("data store " + (store.getStatus() == null ? "unknown" : store.getStatus()));
                    r.setLatencyMs((System.nanoTime() - start) / 1_000_000);
                    return r;
                });
    }

    /**
     * A managed data store: its collections (or indexes, labels), through {@code GET /datastores/{id}/inspect}; an
     * object: 501.
     */
    private Mono<ConnectionInspection> inspectDataStore(Tenant tenant, DataConnection c, String object) {
        graal.systems.system.port.DataStoreManagerInputPort port = this.dataStores == null ? null : this.dataStores.getIfAvailable();
        if (port == null || (object != null && !object.isBlank())) {
            return Mono.error(new graal.systems.core.FeatureDisabledException("connection." + c.getType() + ".inspect"));
        }
        return port.inspectDataStore(tenant, c.getDataStoreId())
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.DATASTORE_NOT_FOUND.wrapAsException(c.getDataStoreId())))
                .map(store -> {
                    ConnectionInspection inspection = new ConnectionInspection();
                    store.getObjects().forEach(o -> inspection.getObjects().add(new ConnectionInspection.Entry(o.getName(), o.getKind(), null)));
                    inspection.setTruncated(store.isTruncated());
                    inspection.setElapsedMs(store.getElapsedMs());
                    return inspection;
                });
    }

    /** A managed stream: reachable if its engine is running (state read on its pod, under {@code /stream/read}). */
    private Mono<ConnectionTestResult> testStream(Tenant tenant, DataConnection c) {
        long start = System.nanoTime();
        graal.systems.system.port.StreamManagerInputPort port = this.streams == null ? null : this.streams.getIfAvailable();
        if (port == null) {
            return Mono.error(new graal.systems.core.FeatureDisabledException("connection." + c.getType()));
        }
        return port.findStreamById(tenant, c.getStreamId())
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.STREAM_NOT_FOUND.wrapAsException(c.getStreamId())))
                .map(stream -> {
                    ConnectionTestResult r = new ConnectionTestResult();
                    r.setOk("running".equals(stream.getStatus()));
                    r.setServer(c.getType());
                    r.setMessage("stream " + (stream.getStatus() == null ? "unknown" : stream.getStatus()));
                    r.setLatencyMs((System.nanoTime() - start) / 1_000_000);
                    return r;
                });
    }

    @Override
    public Mono<ConnectionInspection> inspectConnection(Tenant tenant, Project project, String id, Mono<ConnectionInspectRequest> body) {
        return this.rbacService.doIfPermission(tenant, edit(project), Mono.defer(() -> this.repository.findConnectionById(tenant, project.getId(), id)
                .flatMap(c -> body.defaultIfEmpty(new ConnectionInspectRequest()).flatMap(request -> {
                    String object = DataConnections.object(request.getObject());
                    int limit = request.getLimit() == null ? DEFAULT_LIMIT : request.getLimit();
                    if (limit < 1 || limit > MAX_LIMIT) {
                        return Mono.error(DataConnections.invalid("limit must be between 1 and " + MAX_LIMIT));
                    }
                    int offset = request.getOffset() == null ? 0 : request.getOffset();
                    if (offset < 0 || offset + limit > MAX_OFFSET) {
                        return Mono.error(DataConnections.invalid("offset must be at least 0, and offset + limit at most " + MAX_OFFSET));
                    }
                    // Additive pagination: the probe reads offset + limit rows, the first `offset` are discarded here.
                    return inspectPage(tenant, project, c, object, limit + offset).map(inspection -> skipRows(inspection, offset));
                }))));
    }

    /** Discards the first {@code offset} rows of a preview; {@code truncated} still says whether there are more. */
    static ConnectionInspection skipRows(ConnectionInspection inspection, int offset) {
        if (offset > 0 && inspection.getRows() != null) {
            List<List<Object>> rows = inspection.getRows();
            List<List<Object>> kept = new java.util.ArrayList<>(rows.subList(Math.min(offset, rows.size()), rows.size()));
            rows.clear();
            rows.addAll(kept);
        }
        return inspection;
    }

    private Mono<ConnectionInspection> inspectPage(Tenant tenant, Project project, DataConnection c, String object, int limit) {
        return Mono.defer(() -> {
                    if (kerberized(c)) {
                        // ADR 0114, lot K4: graal-api no longer speaks Kerberos to a customer's KDC. Inspecting a
                        // kerberized connection has no path through a run (yet): cut off, explicitly.
                        return Mono.error(new graal.systems.core.FeatureDisabledException(KERBEROS_INSPECT));
                    }
                    if (DataConnection.S3.equals(c.getType())) {
                        return inspectBucket(tenant, c, object, limit);
                    }
                    if (c.getStreamId() != null) {
                        return inspectStream(tenant, c, object, limit);
                    }
                    if (c.getDataStoreId() != null) {
                        return inspectDataStore(tenant, c, object);
                    }
                    if (c.getDataWarehouseId() != null) {
                        return managedWarehouse(tenant, c.getDataWarehouseId()).flatMap(dw -> DataConnection.TRINO.equals(c.getType())
                                ? inspectSqlEngine(tenant, dw, object, limit)
                                : openSecret(tenant, project, c).flatMap(secret -> {
                            ConnectionProbeAdapter probe = probe(c);
                            return Blocking.call(() -> probe.inspect(c, secret.orElse(null), object, limit, dw));
                        }));
                    }
                    ConnectionProbeAdapter probe = probe(c);
                    return openSecret(tenant, project, c)
                            .flatMap(secret -> Blocking.call(() -> probe.inspect(c, secret.orElse(null), object, limit)));
        });
    }

    @Override
    public Mono<graal.systems.system.OpenedConnection> openConnection(Tenant tenant, String projectId, String id) {
        Project project = new Project();
        project.setId(projectId);
        return this.repository.findConnectionById(tenant, projectId, id)
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.CONNECTION_NOT_FOUND.wrapAsException(id)))
                .flatMap(c -> openSecret(tenant, project, c).map(secret -> new graal.systems.system.OpenedConnection(c, secret.orElse(null))));
    }

    // ── Bucket (S3) ────────────────────────────────────────────────────────────────────────────

    private Mono<ConnectionTestResult> testBucket(Tenant tenant, DataConnection c) {
        long start = System.nanoTime();
        return this.bucketManagerInputPort.findBucketByBucketId(tenant, c.getBucketId())
                .switchIfEmpty(Mono.error(StandardErrorCodes.BUCKET_NOT_FOUND.wrapAsException(c.getBucketId())))
                .flatMap(bucket -> this.bucketManagerInputPort.getChildren(tenant, bucket, prefix(c, null)).take(1).count()
                        .map(n -> {
                            ConnectionTestResult r = new ConnectionTestResult();
                            r.setOk(true);
                            r.setLatencyMs((System.nanoTime() - start) / 1_000_000);
                            r.setMessage("bucket reachable");
                            r.setServer("s3");
                            return r;
                        })
                        .onErrorResume(e -> !(e instanceof graal.systems.core.FeatureDisabledException), e -> {
                            log.warn("Connection {} (s3, bucket {}) unreachable: {}", c.getId(), c.getBucketId(), e.getClass().getSimpleName());
                            ConnectionTestResult r = new ConnectionTestResult();
                            r.setOk(false);
                            r.setLatencyMs((System.nanoTime() - start) / 1_000_000);
                            r.setMessage("bucket unreachable");
                            return Mono.just(r);
                        }));
    }

    private Mono<ConnectionInspection> inspectBucket(Tenant tenant, DataConnection c, String object, int limit) {
        long start = System.nanoTime();
        return this.bucketManagerInputPort.findBucketByBucketId(tenant, c.getBucketId())
                .switchIfEmpty(Mono.error(StandardErrorCodes.BUCKET_NOT_FOUND.wrapAsException(c.getBucketId())))
                .flatMap(bucket -> {
                    String key = prefix(c, object);
                    if (object == null || object.endsWith("/")) {
                        return this.bucketManagerInputPort.getChildren(tenant, bucket, key).take(1000).collectList().map(files -> {
                            ConnectionInspection inspection = new ConnectionInspection();
                            inspection.setObject(object);
                            files.forEach(f -> inspection.getObjects().add(new ConnectionInspection.Entry(f.getName(),
                                    f.isDirectory() ? "directory" : "file",
                                    f.getMetadata() == null ? null : f.getMetadata().getSize())));
                            inspection.setTruncated(files.size() >= 1000);
                            inspection.setElapsedMs((System.nanoTime() - start) / 1_000_000);
                            return inspection;
                        });
                    }
                    ConnectionProbeAdapter parser = this.probes.stream().filter(p -> p.supports("file")).findFirst()
                            .orElseThrow(() -> new graal.systems.core.FeatureDisabledException("connection.preview"));
                    return this.bucketManagerInputPort.downloadFile(tenant, bucket, key)
                            .flatMap(blob -> {
                                Long size = blob.getMetadata() == null ? null : blob.getMetadata().getSize();
                                if (size != null && size > MAX_PREVIEW_BYTES) {
                                    return Mono.error(DataConnections.invalid("file too large to preview (more than " + MAX_PREVIEW_BYTES + " bytes)"));
                                }
                                return blob.toBytes();
                            })
                            .flatMap(bytes -> Blocking.call(() -> {
                                ConnectionInspection inspection = parser.preview(object, bytes, limit);
                                inspection.setObject(object);
                                inspection.setElapsedMs((System.nanoTime() - start) / 1_000_000);
                                return inspection;
                            }));
                });
    }

    private static String prefix(DataConnection c, String object) {
        String base = c.getPath() == null ? "" : c.getPath().replaceAll("^/+", "");
        if (!base.isEmpty() && !base.endsWith("/")) {
            base = base + "/";
        }
        String key = base + (object == null ? "" : object.replaceAll("^/+", ""));
        return key.isEmpty() ? "/" : key;
    }

    // ── Secret, bucket: the references of a connection ─────────────────────────────────────────

    /**
     * The designated secret must exist, be READ by the caller, and be BOUND to the project and the
     * destination; the bucket of an S3 connection must be readable. Nothing is opened here.
     */
    /**
     * Publishing the tables of a metastore in the TENANT's catalog (ADR 0106, lot H2b) makes them readable
     * outside the project: the permission to create in the catalog is also needed ({@code /catalog/create} on
     * the tenant), only when putting into publication — modifying an already published connection requires
     * nothing more.
     */
    private Mono<DataConnection> publication(Tenant tenant, DataConnection old, DataConnection c) {
        if (!Boolean.TRUE.equals(c.getCatalogSync()) || old != null && Boolean.TRUE.equals(old.getCatalogSync())) {
            return Mono.just(c);
        }
        return this.rbacService.hasPermission(tenant, CommonActions.CATALOG, tenant.getId(), CommonActions.CATALOG_CREATE)
                .flatMap(allowed -> allowed ? Mono.just(c)
                        : Mono.error(StandardErrorCodes.UNAUTHORIZED.wrapAsException(
                        "catalog_sync publishes to the tenant catalog: /catalog/create on the tenant is required")));
    }

    private Mono<DataConnection> checkReferences(Tenant tenant, Project project, DataConnection c) {
        Mono<DataConnection> checked = Mono.just(c);
        if (c.designatesKerberosIdentity()) {
            // ADR 0114, lot K2: a Kerberos identity of the SAME project (an identity of another project or another
            // tenant does not exist here). Read without a permission of its own: /project/edit on the project is already
            // checked.
            checked = this.kerberosIdentities == null
                    ? Mono.error(new graal.systems.core.FeatureDisabledException("kerberos.identities"))
                    : this.kerberosIdentities.findIdentityInTenant(tenant.getId(), c.getKerberosIdentityId())
                    .filter(identity -> project.getId().equals(identity.getProjectId()))
                    .switchIfEmpty(Mono.error(() -> DataConnections.invalid("kerberos_identity_id is not a Kerberos identity of the project"
                            + " (GET /projects/" + project.getId() + "/kerberos-identities)")))
                    // ADR 0114, lot K3b: HDFS delegation tokens only serve an hdfs connection.
                    .flatMap(identity -> KerberosIdentity.CLUSTER_SECRET.equals(identity.getSource())
                            && KerberosIdentity.CONTENT_DELEGATION_TOKEN.equals(identity.getContent())
                            && !DataConnection.HDFS.equals(c.getType())
                            ? Mono.<DataConnection>error(DataConnections.invalid("kerberos_identity_id designates Hadoop delegation tokens"
                            + " (content delegation-token): they serve hdfs connections only"))
                            : Mono.just(c));
        }
        if (c.getSecretId() != null) {
            checked = this.rbacService.hasPermission(tenant, CommonActions.SECRET, c.getSecretId(), CommonActions.SECRET_READ)
                    .flatMap(allowed -> allowed
                            ? systemSecret(tenant, c.getSecretId()).flatMap(secret -> bound(project, c, secret)).thenReturn(c)
                            : Mono.error(StandardErrorCodes.CONNECTION_SECRET.wrapAsException(
                            "secret " + c.getSecretId() + " cannot be read by the caller (/secret/read)")));
        }
        if (DataConnection.S3.equals(c.getType())) {
            checked = checked.flatMap(x -> this.bucketManagerInputPort.findBucketByBucketId(tenant, c.getBucketId())
                    .switchIfEmpty(Mono.error(StandardErrorCodes.BUCKET_NOT_FOUND.wrapAsException(c.getBucketId())))
                    .thenReturn(x));
        }
        return checked;
    }

    /** The secret, read under the system identity (the caller's permission was checked before). */
    private Mono<Secret> systemSecret(Tenant tenant, String id) {
        return SystemAuthentications.runAsSystem(this.secretManagerInputPort.findSecretById(tenant, id), tenant.getId(), this.issuerOrigin)
                .switchIfEmpty(Mono.error(StandardErrorCodes.CONNECTION_SECRET.wrapAsException("secret " + id + " does not exist")));
    }

    /** The secret carries the project label and the destination one; it is not a bucket secret. */
    static Mono<Secret> bound(Project project, DataConnection c, Secret secret) {
        Map<String, String> labels = secret.getLabels() == null ? Map.of() : secret.getLabels();
        if (labels.containsKey(LowCodeCredentials.SECRET_BUCKET_LABEL)) {
            return Mono.error(StandardErrorCodes.CONNECTION_SECRET.wrapAsException("secret " + secret.getId() + " belongs to a bucket"));
        }
        if (!project.getId().equals(labels.get(LowCodeCredentials.PROJECT_LABEL))) {
            return Mono.error(StandardErrorCodes.CONNECTION_SECRET.wrapAsException("secret " + secret.getId()
                    + " is not bound to the project (label " + LowCodeCredentials.PROJECT_LABEL + ")"));
        }
        if ("true".equals(labels.get(LowCodeCredentials.SECRET_PASSWORD_LABEL))) {
            // ADR 0114, K2 (PR 3): the password of a Kerberos identity only serves its identity.
            return Mono.error(StandardErrorCodes.CONNECTION_SECRET.wrapAsException("secret " + secret.getId()
                    + " is the password of a Kerberos identity (label " + LowCodeCredentials.SECRET_PASSWORD_LABEL + "): only its identity uses it"));
        }
        boolean keytab = "true".equals(labels.get(LowCodeCredentials.SECRET_KEYTAB_LABEL));
        if (keytab != c.kerberos()) {
            return Mono.error(StandardErrorCodes.CONNECTION_SECRET.wrapAsException("secret " + secret.getId()
                    + (c.kerberos() ? " must carry the label " + LowCodeCredentials.SECRET_KEYTAB_LABEL + "=true (the keytab of a Kerberos connection)"
                    : " is a Kerberos keytab (label " + LowCodeCredentials.SECRET_KEYTAB_LABEL + "): only a Kerberos connection uses it")));
        }
        // ADR 0112: for an OAuth mode, the host of token_url — where the client secret (or the key assertion) goes.
        String destination = c.secretDestination();
        if (destination == null || !destination.equals(labels.get(LowCodeCredentials.SECRET_HOST_LABEL))) {
            return Mono.error(StandardErrorCodes.CONNECTION_SECRET.wrapAsException("secret " + secret.getId()
                    + " is not bound to " + destination + " (label " + LowCodeCredentials.SECRET_HOST_LABEL + ")"));
        }
        // ADR 0112 (review of 2026-11-05): the obtained token goes to base_url; the secret also binds that host.
        String api = c.secretApiDestination();
        if (c.oauth() && (api == null || !api.equals(labels.get(LowCodeCredentials.SECRET_API_HOST_LABEL)))) {
            return Mono.error(StandardErrorCodes.CONNECTION_SECRET.wrapAsException("secret " + secret.getId()
                    + " is not bound to the API " + api + " (label " + LowCodeCredentials.SECRET_API_HOST_LABEL
                    + "; the token obtained with it is sent there)"));
        }
        return Mono.just(secret);
    }

    /**
     * The secret value, rechecked (caller's permission, binding) at the time of opening it. For a kerberized
     * {@code hdfs} connection, the value is a BINARY keytab: it stays in base64 (decoding it as UTF-8 would
     * corrupt it), the probe decodes it itself (ADR 0105, lot H1).
     */
    private Mono<java.util.Optional<String>> openSecret(Tenant tenant, Project project, DataConnection c) {
        if (c.getSecretId() == null) {
            return Mono.just(java.util.Optional.empty());
        }
        if (c.platformManaged()) {
            // ADR 0108: the secret of the PLATFORM connection (credentials graal generated, sealed) is
            // not a user's: it is opened as system, like the password of a warehouse — the permission that
            // counts is the one on the resource (read back by the caller of openSecret), not /secret/read.
            return systemSecret(tenant, c.getSecretId())
                    .map(secret -> java.util.Optional.of(secret.getData() == null ? ""
                            : new String(Base64.getDecoder().decode(secret.getData()), StandardCharsets.UTF_8)));
        }
        return checkReferences(tenant, project, c)
                .then(systemSecret(tenant, c.getSecretId()))
                .map(secret -> java.util.Optional.of(secret.getData() == null ? ""
                        : c.kerberos() ? secret.getData()
                        : new String(Base64.getDecoder().decode(secret.getData()), StandardCharsets.UTF_8)));
    }

    @Override
    public Flux<graal.systems.system.ConnectionKind> findConnectionKinds() {
        return Blocking.callMany(() -> this.databaseKinds.all().stream().map(this::summary).toList());
    }

    private graal.systems.system.ConnectionKind summary(graal.systems.system.DatabaseKinds.Declared kind) {
        boolean present = this.probes.stream().anyMatch(p -> p.hasDriver(kind.driverClass()));
        return new graal.systems.system.ConnectionKind(kind.id(), kind.label(), lower(kind.databaseName()),
                kind.defaultPort(kind.defaultEncryption()), lower(kind.defaultEncryption()),
                kind.encryptions().stream().map(m -> new graal.systems.system.ConnectionKind.SslMode(lower(m), kind.defaultPort(m))).toList(),
                kind.uses().stream().map(DataConnectionManager::lower).toList(),
                present, present ? null : kind.driverInstructions(), kind.verified());
    }

    private static String lower(Enum<?> value) {
        return value.name().toLowerCase(Locale.ROOT);
    }

    private ConnectionProbeAdapter probe(DataConnection c) {
        return this.probes.stream().filter(p -> p.supports(c.getType())).findFirst()
                .orElseThrow(() -> new graal.systems.core.FeatureDisabledException("connection." + c.getType().toLowerCase(Locale.ROOT)));
    }

    private static Mono<String> currentUser() {
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .filter(a -> a instanceof graal.systems.core.InternalAuthentication ia && ia.getUser() != null)
                .map(a -> ((graal.systems.core.InternalAuthentication) a).getUser().getId());
    }

    private static DataConnection copy(DataConnection c) {
        DataConnection d = new DataConnection();
        org.springframework.beans.BeanUtils.copyProperties(c, d);
        return d;
    }
}
