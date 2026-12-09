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
 * Les connexions de données d'un projet (lot L07, 2026-10-10, ADR 0071) : CRUD, test et inspection
 * (F1.8 : schéma et aperçu à la création).
 *
 * <h2>Droits</h2>
 * <ul>
 *   <li>lister, lire : {@code /project/read} sur le projet ;</li>
 *   <li>créer, modifier, supprimer, TESTER, INSPECTER : {@code /project/edit} — tester ouvre le
 *       secret et lit des données de la source ;</li>
 *   <li>désigner un secret : en plus {@code /secret/read} sur ce secret, et le secret doit être LIÉ
 *       au projet ({@code graal.systems/project}) et à la destination ({@code lowcode-host} =
 *       {@code hôte:port}) — la règle des secrets low-code (57b6b1a7) : un mot de passe ne part
 *       jamais ailleurs que là où son auteur l'a déclaré. Un secret de bucket est refusé ;</li>
 *   <li>une connexion S3 désigne un bucket : il doit se lire ({@code /bucket/read}).</li>
 * </ul>
 * <p>Le corps est lu APRÈS le droit ({@code RightBeforeValidationTest}).</p>
 */
@Slf4j
@Service
public class DataConnectionManager implements DataConnectionManagerInputPort {

    static final int DEFAULT_LIMIT = 20;
    /** ADR 0114, lot K4 : les fonctions coupées d'une connexion kerbérisée depuis que graal-api ne parle plus Kerberos. */
    static final String KERBEROS_INSPECT = "connection.kerberos.inspect";
    static final String KERBEROS_CATALOG = "connection.kerberos.catalog";
    /** ADR 0114, K2 : le test d'une connexion à {@code kerberos_identity_id}, branché sur la sonde K4 avec les ressources K2. */
    static final String KERBEROS_IDENTITY_TEST = "connection.kerberos-identity.test";

    /** Une connexion qui parle Kerberos, quelle que soit la forme (principal, KDC géré, identité K2). */
    private static boolean kerberized(DataConnection c) {
        return c.kerberos() || c.managedKerberos() || c.getKerberosIdentityId() != null && !c.getKerberosIdentityId().isBlank();
    }
    static final int MAX_LIMIT = 100;
    /** Lignes qu'un aperçu peut sauter ({@code offset}) : la sonde lit {@code offset + limit} lignes, jamais plus de ce plafond. */
    static final int MAX_OFFSET = 1000;
    /** Au-delà, un fichier de bucket n'est pas téléchargé pour un aperçu. */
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
     * Ce que la projection Kerberos d'un run lit, UNE fois par lecture : le KDC géré du locataire (situé), ses realms
     * déclarés, et les identités que ses connexions désignent (par id dans le locataire ; le projet est vérifié par
     * {@link #project}). Sans KDC géré ou sans dépôt des identités (tests qui construisent ce gestionnaire à la main) :
     * vides — une connexion qui en dépend reste non projetée et le run est refusé en la nommant.
     */
    record KerberosContext(java.util.Optional<graal.systems.system.ManagedKdc> kdc, java.util.Map<String, KerberosRealm> realmsById,
                           java.util.Map<String, KerberosIdentity> identities) {

        /** Un realm par son NOM : déclaré, ou celui du KDC géré (projection en lecture seule). */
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
     * ADR 0114, lot K2 (PR 3) : une connexion kerbérisée lue pour un RUN devient en mémoire une connexion kerbérisée comme
     * celles d'avant — principal et KDC posés — et porte sa {@link KerberosProjection} : l'identité EXPLICITE
     * ({@code kerberos_identity_id} : principal de l'identité, KDC de son realm déclaré, ou {@code run/<projet>} du KDC géré)
     * ou IMPLICITE ({@code kerberos_principal}, {@code kerberos_managed} : lot KG1, {@link #withManagedIdentity}), et les
     * realms de ses principaux de service. Le secret n'est PAS posé ({@code secret_id} reste vide pour une identité
     * explicite) : il ne s'ouvre qu'au lancement sous l'identité du job. Une identité introuvable, d'un autre projet ou
     * d'un realm sans KDC, ou des jetons de délégation (K3b) cités par une connexion qui n'est pas {@code hdfs} : laissée telle quelle (non projetée), et le run est refusé ({@code RunConnections#select}).
     * Rien n'est écrit.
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
                    // Sans KDC géré : kerberos_managed sans principal, que KerberosConnections refuse (KERBEROS_KDC_NOT_FOUND).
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
                // ADR 0114, lot K3 : le Secret du cluster du client, jamais lu ici. Jetons de délégation (K3b) : `hdfs`
                // seulement, et AUCUN KDC (ni kinit, ni krb5.conf, ni sortie vers un KDC) ; keytab : les KDC du realm.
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
            // Jetons de délégation (K3b) : aucun realm de service non plus — aucune sortie vers un KDC.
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

    /** Le realm du principal de SERVICE de la connexion, quand ce n'est pas celui de l'identité et qu'on le connaît. */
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
     * Lot KG1 : une connexion {@code kerberos_managed}, lue pour un RUN, devient en mémoire une connexion kerbérisée comme
     * les autres — principal {@code run/<projet>@REALM}, KDC {@code <kdc>.<ns>.svc.cluster.local:88} — pour que les
     * sources (HDFS, métastore, Spark, egress) la lisent sans le savoir. Sans KDC géré : laissée telle quelle (non
     * kerbérisée), et {@code KerberosConnections} refuse le run en le nommant. Rien n'est écrit.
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

    /** ADR 0114, lot K2 : les identités Kerberos des projets ; absent des tests qui construisent ce gestionnaire à la main. */
    private graal.systems.system.adapter.KerberosIdentityRepositoryAdapter kerberosIdentities;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setKerberosIdentities(graal.systems.system.adapter.KerberosIdentityRepositoryAdapter kerberosIdentities) {
        this.kerberosIdentities = kerberosIdentities;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setManagedKdcs(org.springframework.beans.factory.ObjectProvider<graal.systems.system.port.ManagedKdcManagerInputPort> managedKdcs) {
        this.managedKdcs = managedKdcs;
    }

    // ── ADR 0108 : les ressources gérées qu'une connexion désigne ───────────────────────────────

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
     * L'entrepôt GÉRÉ que désigne la connexion (ADR 0108), lu dans le locataire de l'APPEL (un identifiant d'un autre
     * locataire n'existe pas : 400 {@code DATAWAREHOUSE_NOT_FOUND}, comme un {@code bucket_id} inconnu) et sous le droit de l'appelant de LE LIRE ({@code /datawarehouse/read}) : le droit
     * de lire l'entrepôt est le droit de l'explorer, comme pour son éditeur SQL. Un entrepôt externe, ou un schéma du
     * Trino de la plateforme, n'est pas géré : 400 — c'est une connexion ordinaire qu'il faut, sous la règle stricte.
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
     * Une connexion de base qui désigne un entrepôt géré : même moteur, et l'hôte et le port de l'ENTREPÔT (posés par
     * le serveur) remplacent ceux du corps ; la base de l'entrepôt à défaut d'une base nommée.
     */
    private Mono<DataConnection> resolveWarehouse(Tenant tenant, DataConnection c) {
        if (c.managedKerberos()) {
            // Lot KG1 : kerberos_managed sans KDC géré du locataire → 400 nommé, avant toute écriture.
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
                        // ADR 0114, lot K4 : plus de session Kerberos dans graal-api, donc plus de récolte d'un
                        // métastore kerbérisé depuis graal-api (le catalogue passe par un run : à faire).
                        return Mono.error(new graal.systems.core.FeatureDisabledException(KERBEROS_CATALOG));
                    }
                    graal.systems.system.adapter.CatalogHarvestAdapter harvester = this.probes.stream()
                            .filter(p -> p instanceof graal.systems.system.adapter.CatalogHarvestAdapter h && h.supports(c.getType()))
                            .map(graal.systems.system.adapter.CatalogHarvestAdapter.class::cast)
                            .findFirst()
                            .orElseThrow(() -> new graal.systems.core.FeatureDisabledException("connection." + c.getType() + ".catalog"));
                    Project project = new Project();
                    project.setId(c.getProjectId());
                    // La liaison du secret (projet, destination, label de keytab) est revérifiée, comme pour un test.
                    return openSecret(tenant, project, c)
                            .flatMap(secret -> Blocking.call(() -> harvester.harvest(c, secret.orElse(null), max)));
                });
    }

    @Override
    public Mono<DataConnection> createConnection(Tenant tenant, Project project, Mono<DataConnection> body) {
        return this.rbacService.doIfPermission(tenant, edit(project), Mono.defer(() -> body
                .switchIfEmpty(Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("body")))
                .map(DataConnections::validate)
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
                                // ADR 0108 : la connexion de la plateforme ne change que de nom, de description, de
                                // schéma et de chemin ; hôte, port, utilisateur, secret et ressource sont ceux du serveur.
                                ? Mono.fromCallable(() -> DataConnections.managedEdit(old, c, this.instantFactory.now()))
                                .flatMap(m -> this.repository.updateConnection(tenant, m))
                                : Mono.fromCallable(() -> DataConnections.validate(c))
                                .flatMap(v -> resolveWarehouse(tenant, v))
                                .flatMap(v -> updateOrdinary(tenant, project, old, v))))));
    }

    private Mono<DataConnection> updateOrdinary(Tenant tenant, Project project, DataConnection old, DataConnection patched) {
        return Mono.just(patched)
                        .flatMap(c -> {
                            // Identité, rattachement et historique ne se patchent pas.
                            c.setId(old.getId());
                            c.setProjectId(old.getProjectId());
                            c.setOwner(old.getOwner());
                            c.setCreated(old.getCreated());
                            c.setUpdated(this.instantFactory.now());
                            // Une nouvelle destination SFTP n'hérite pas de l'empreinte de l'ancienne.
                            if (DataConnection.SFTP.equals(c.getType()) && !java.util.Objects.equals(c.destination(), old.destination())
                                    && java.util.Objects.equals(c.getHostKey(), old.getHostKey())) {
                                c.setHostKey(null);
                            }
                            return publication(tenant, old, c).flatMap(x -> checkReferences(tenant, project, x));
                        })
                        .flatMap(c -> this.repository.updateConnection(tenant, c));
    }

    /**
     * ADR 0108 : la connexion de la PLATEFORME part avec sa ressource ; tant que la ressource existe, la supprimer à la
     * main est refusé (400) — elle reviendrait au prochain rattrapage, et la ressource perdrait sa connexion. Une
     * ressource déjà partie (ligne restée orpheline) : la suppression passe.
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

    /** La ressource gérée que désigne la connexion existe encore (lue sans droit : c'est une garde, rien n'est rendu). */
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
                        // ADR 0114, K2 (PR 3) : une connexion qui désigne une IDENTITÉ Kerberos passe par la sonde du run
                        // éphémère (K4), l'identité projetée comme pour un run — jamais un test en authentification simple.
                        return testIdentity(tenant, project, c, infrastructureId);
                    }
                    if (graal.systems.system.ConnectionTestRuns.kerberos(c)) {
                        // ADR 0114, lot K4 : graal-api ne parle plus Kerberos ; le test est un run éphémère qui porte le
                        // ticket de la connexion (keytab du coffre ou KDC géré) et fait le geste minimal du type.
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
                        // ADR 0108 : l'entrepôt GÉRÉ du locataire, relu sous le droit de l'appelant à CHAQUE test.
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
                        // ADR 0071, addendum du 2026-11-04 : graal-api n'a pas de sortie Internet générique, le test
                        // passe par un run de graal-run. La garde de destination d'abord, comme la sonde directe.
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
     * ADR 0114, lot K4 : le test d'une connexion kerbérisée, TOUJOURS par un run ({@code ConnectionTestRunInputPort},
     * quel que soit {@code test-in-run.enabled}, qui ne règle que {@code http}). Keytab du coffre : ouverte ici sous les
     * règles d'un test (droit de l'appelant, liaison au projet et à la destination, label de keytab), elle ne part
     * qu'au Secret du run, lue par le seul init-container {@code kinit}. KDC géré : l'identité {@code run/<projet>} du
     * run, comme pour un run ordinaire (aucune keytab ici : l'ordonnanceur la calcule). Ni destination ni KDC ne sont
     * joints par graal-api : la sortie du run est celle d'un run qui cite la connexion ({@code RunConnections}).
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
     * ADR 0114, lot K2 (PR 3) : le test d'une connexion qui désigne une identité Kerberos, par le run éphémère du lot K4
     * avec l'identité PROJETÉE comme pour un run ({@link #project}). KDC géré : {@code run/<projet>}, aucune clé ici.
     * Keytab ou mot de passe : le secret de l'identité ouvert sous le droit de l'APPELANT (le job du test n'a pas
     * d'identité, règle 9 de {@code backend/CLAUDE.md}) — {@code /secret/read}, lié au projet, label de SA source et de
     * son realm ({@code KerberosIdentityManager#labelProblem}) — remis tel quel (base64) au seul Secret du run.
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
                        // ADR 0114, lot K3 : aucune clé ici (graal ne lit jamais le Secret) ; le run du test part sur
                        // l'infrastructure de l'identité, seule à pouvoir monter ce Secret (une autre : 400 au lancement).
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
     * Ce que la sonde en run reçoit au Secret du run (ADR 0112) : pour un mode OAuth, la preuve du client — le secret
     * client, ou l'assertion que graal-api signe ici avec la clé du compte de service, qui ne part donc jamais dans le
     * run ; sinon le secret tel quel. Une clé illisible : 400 {@code CONNECTION_SECRET} nommé, sans valeur.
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
     * Le test d'une connexion {@code http} par un run (ADR 0071, addendum du 2026-11-04) ; absent ou coupé
     * ({@code graal.connections.test-in-run.enabled}) : appel direct depuis graal-api (k3d, sur site). Par setter
     * (facultatif : les tests construisent ce gestionnaire à la main).
     */
    private ConnectionTestRunInputPort connectionTestRuns;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setConnectionTestRuns(ConnectionTestRunInputPort connectionTestRuns) {
        this.connectionTestRuns = connectionTestRuns;
    }

    // ── Trino dédié, Starburst, flux : par le chemin de LEUR ressource (ADR 0108) ─────────────────

    private static final java.util.regex.Pattern IDENT = java.util.regex.Pattern.compile("^[A-Za-z_][A-Za-z0-9_$]{0,127}$");

    /** Un Trino dédié ou un Starburst : la requête part par l'entrepôt (politique, certificat épinglé, droit de lecture). */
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
                        && ("DATAWAREHOUSE_UNAVAILABLE".equals(ie.getError().getCode()) || "DATAWAREHOUSE_QUERY_FAILED".equals(ie.getError().getCode())), e -> {
                    ConnectionTestResult result = new ConnectionTestResult();
                    result.setOk(false);
                    result.setMessage("connection failed (unreachable, stopped, or refused)");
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
        // Chaque partie validée puis quotée : aucun texte de l'utilisateur n'arrive tel quel dans le SQL.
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
     * La connexion {@code managed} d'un flux sert le même explorateur que le flux (ADR 0108) : sans objet, ses
     * sujets ; avec, un sujet, ses partitions et ses derniers messages (colonnes partition, offset, timestamp, key, value).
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

    /** ADR 0120 : les magasins gérés ; absent des tests qui construisent ce gestionnaire à la main. */
    private org.springframework.beans.factory.ObjectProvider<graal.systems.system.port.DataStoreManagerInputPort> dataStores;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setDataStores(org.springframework.beans.factory.ObjectProvider<graal.systems.system.port.DataStoreManagerInputPort> dataStores) {
        this.dataStores = dataStores;
    }

    /** Un magasin géré (ADR 0120) : joignable s'il tourne (état lu sur ses pods, sous {@code /datastore/read}). */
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

    /** Un magasin géré : ses collections (ou index, labels), par {@code GET /datastores/{id}/inspect} ; un objet : 501. */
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

    /** Un flux géré : joignable si son moteur tourne (état lu sur son pod, sous {@code /stream/read}). */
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
                    // Pagination additive : la sonde lit offset + limit lignes, les `offset` premières sont écartées ici.
                    return inspectPage(tenant, project, c, object, limit + offset).map(inspection -> skipRows(inspection, offset));
                }))));
    }

    /** Écarte les {@code offset} premières lignes d'un aperçu ; {@code truncated} dit toujours s'il en reste après. */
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
                        // ADR 0114, lot K4 : graal-api ne parle plus Kerberos au KDC d'un client. L'inspection d'une
                        // connexion kerbérisée n'a pas (encore) de chemin par un run : coupée, nommée.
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

    // ── Secret, bucket : les références d'une connexion ─────────────────────────────────────────

    /**
     * Le secret désigné doit exister, se LIRE par l'appelant, et être LIÉ au projet et à la
     * destination ; le bucket d'une connexion S3 doit se lire. Rien n'est ouvert ici.
     */
    /**
     * Publier les tables d'un métastore dans le catalogue du LOCATAIRE (ADR 0106, lot H2b) les rend lisibles hors du
     * projet : il faut aussi le droit de créer au catalogue ({@code /catalog/create} sur le locataire), à la mise en
     * publication seulement — modifier une connexion déjà publiée n'exige rien de plus.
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
            // ADR 0114, lot K2 : une identité Kerberos du MÊME projet (une identité d'un autre projet ou d'un autre
            // locataire n'existe pas ici). Lue sans droit propre : /project/edit sur le projet est déjà vérifié.
            checked = this.kerberosIdentities == null
                    ? Mono.error(new graal.systems.core.FeatureDisabledException("kerberos.identities"))
                    : this.kerberosIdentities.findIdentityInTenant(tenant.getId(), c.getKerberosIdentityId())
                    .filter(identity -> project.getId().equals(identity.getProjectId()))
                    .switchIfEmpty(Mono.error(() -> DataConnections.invalid("kerberos_identity_id is not a Kerberos identity of the project"
                            + " (GET /projects/" + project.getId() + "/kerberos-identities)")))
                    // ADR 0114, lot K3b : des jetons de délégation HDFS ne servent qu'une connexion hdfs.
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

    /** Le secret, lu sous l'identité système (le droit de l'appelant a été vérifié avant). */
    private Mono<Secret> systemSecret(Tenant tenant, String id) {
        return SystemAuthentications.runAsSystem(this.secretManagerInputPort.findSecretById(tenant, id), tenant.getId(), this.issuerOrigin)
                .switchIfEmpty(Mono.error(StandardErrorCodes.CONNECTION_SECRET.wrapAsException("secret " + id + " does not exist")));
    }

    /** Le secret porte le label du projet et celui de la destination ; ce n'est pas un secret de bucket. */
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
            // ADR 0114, K2 (PR 3) : le mot de passe d'une identité Kerberos ne sert que son identité.
            return Mono.error(StandardErrorCodes.CONNECTION_SECRET.wrapAsException("secret " + secret.getId()
                    + " is the password of a Kerberos identity (label " + LowCodeCredentials.SECRET_PASSWORD_LABEL + "): only its identity uses it"));
        }
        boolean keytab = "true".equals(labels.get(LowCodeCredentials.SECRET_KEYTAB_LABEL));
        if (keytab != c.kerberos()) {
            return Mono.error(StandardErrorCodes.CONNECTION_SECRET.wrapAsException("secret " + secret.getId()
                    + (c.kerberos() ? " must carry the label " + LowCodeCredentials.SECRET_KEYTAB_LABEL + "=true (the keytab of a Kerberos connection)"
                    : " is a Kerberos keytab (label " + LowCodeCredentials.SECRET_KEYTAB_LABEL + "): only a Kerberos connection uses it")));
        }
        // ADR 0112 : pour un mode OAuth, l'hôte de token_url — là où part le secret client (ou l'assertion de la clé).
        String destination = c.secretDestination();
        if (destination == null || !destination.equals(labels.get(LowCodeCredentials.SECRET_HOST_LABEL))) {
            return Mono.error(StandardErrorCodes.CONNECTION_SECRET.wrapAsException("secret " + secret.getId()
                    + " is not bound to " + destination + " (label " + LowCodeCredentials.SECRET_HOST_LABEL + ")"));
        }
        // ADR 0112 (revue du 2026-11-05) : le jeton obtenu part vers base_url ; le secret lie aussi cet hôte.
        String api = c.secretApiDestination();
        if (c.oauth() && (api == null || !api.equals(labels.get(LowCodeCredentials.SECRET_API_HOST_LABEL)))) {
            return Mono.error(StandardErrorCodes.CONNECTION_SECRET.wrapAsException("secret " + secret.getId()
                    + " is not bound to the API " + api + " (label " + LowCodeCredentials.SECRET_API_HOST_LABEL
                    + "; the token obtained with it is sent there)"));
        }
        return Mono.just(secret);
    }

    /**
     * La valeur du secret, revérifiée (droit de l'appelant, liaison) au moment de l'ouvrir. Pour une connexion
     * {@code hdfs} kerbérisée, la valeur est une keytab BINAIRE : elle reste en base64 (la décoder en UTF-8 la
     * corromprait), la sonde la décode elle-même (ADR 0105, lot H1).
     */
    private Mono<java.util.Optional<String>> openSecret(Tenant tenant, Project project, DataConnection c) {
        if (c.getSecretId() == null) {
            return Mono.just(java.util.Optional.empty());
        }
        if (c.platformManaged()) {
            // ADR 0108 : le secret de la connexion de la PLATEFORME (identifiants que graal a générés, scellés) n'est
            // pas celui d'un utilisateur : il s'ouvre comme système, comme le mot de passe d'un entrepôt — le droit qui
            // compte est celui sur la ressource (relu par l'appelant de openSecret), pas /secret/read.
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
