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
 * Les magasins GÉRÉS non SQL ({@code /datastores}, ADR 0120) : Neo4j, Milvus, Qdrant, OpenSearch, à côté des entrepôts
 * (dont le code ne bouge pas).
 *
 * <ul>
 *   <li><b>Droits</b> (ADR 0096) : {@code /datastore/create} sur le LOCATAIRE (un magasin est toujours géré : il consomme
 *       le calcul de l'infrastructure), {@code /project/edit} pour le rattacher ; lire, modifier, supprimer sur le magasin ;
 *       le créateur en devient Data Store Owner. Le droit est contrôlé AVANT toute validation du corps.</li>
 *   <li><b>Politique</b> (§3, D4) : moteur coupé ou sans implémentation → 501 {@code datastore.<engine>} ; Neo4j Enterprise
 *       sans licence attestée → 501 {@code datastore.neo4j-enterprise} ; réplication hors des bornes → 400
 *       {@code DATASTORE_INVALID} qui nomme le champ.</li>
 *   <li><b>Ordre de création</b> : tout ce qui peut refuser (politique, quota {@code datastores.max}, lieu, type
 *       d'instance, stockage, quotas de ressources) AVANT le coffre, la ligne et le cluster ; puis les secrets, TOUS
 *       TENUS (lecture seule, écriture, administration ; revue du 2026-11-14 : {@code /secret/read} n'en ouvre aucun),
 *       la ligne, le déploiement. Moteur à compte unique (Neo4j Community) : pas de secret de lecture. Si le cluster
 *       refuse, ni la ligne ni les secrets ne restent.</li>
 *   <li><b>Échelle</b> : un PATCH de {@code replication.replicas} vaut mise à l'échelle ; la montée passe le quota sur
 *       l'écart ; la DESCENTE répond 501 {@code datastore.scale-down} tant que le drapeau d'exécution
 *       {@code graal.datastore.scale-down.enabled} est faux (ADR 0107), 501 {@code datastore.<engine>.scale-down} pour un
 *       moteur qui ne sait pas retirer un membre (Milvus, Neo4j Community) ; sinon un pas à la fois, magasin en marche :
 *       drainage propre au moteur, StatefulSet − 1, volume de l'ordinal retiré supprimé, membre oublié (lot 9).</li>
 * </ul>
 */
@Slf4j
@Service
public class DataStoreManager implements DataStoreManagerInputPort {

    /** La fonction que nomme le 501 d'une descente d'échelle tant qu'elle n'est pas prouvée (ADR 0120 §3, lot 9). */
    public static final String SCALE_DOWN_FEATURE = "datastore.scale-down";
    /** Neo4j Enterprise sans licence attestée pour le locataire (ADR 0120, D3). */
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

    /** Le déploiement ; absent quand l'ordonnanceur Kubernetes est coupé (tout magasin répond alors 501). */
    private DataStoreSchedulerAdapter scheduler;

    @Setter
    @Value("${graal.datastore.scale-down.enabled:false}")
    private boolean scaleDownEnabled;

    /** Lot 9 : l'attente bornée du drainage d'un membre, puis celle du départ de son pod. */
    @Setter
    @Value("${graal.datastore.scale-down.timeout:PT10M}")
    private Duration scaleDownTimeout = Duration.ofMinutes(10);

    @Setter
    @Value("${keycloak.issuers:}")
    private String issuerOrigin;

    /** L'état d'un magasin de la liste : au-delà, {@code unknown} (une infrastructure lente ne bloque pas la liste). */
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

    // ── Lecture ─────────────────────────────────────────────────────────────────────────────────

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

    /** L'état lu dans le cluster et ce que le moteur pose sur ses options ; {@code unknown} si rien ne répond. */
    Mono<DataStore> withStatus(Tenant tenant, DataStore dataStore) {
        decorate(dataStore);
        if (this.scheduler == null) {
            dataStore.setStatus(DataStore.UNKNOWN);
            return Mono.just(dataStore);
        }
        return Mono.defer(() -> this.scheduler.findStatus(tenant, dataStore))
                .onErrorResume(e -> {
                    log.debug("Magasin {} : état illisible ({})", dataStore.getId(), e.getClass().getSimpleName());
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

    // ── Création ────────────────────────────────────────────────────────────────────────────────

    /**
     * {@code @Transactional} : les quotas de ressources passent sous le verrou du locataire ({@link DataStoreQuotaGuard}),
     * tenu jusqu'au commit de la ligne qui fait compter le magasin.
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
            // Rôle, empreinte, noms, namespace, labels : refusés ici, en 400 nommé, avant tout coffre et tout cluster.
            try {
                ecphoria.validate();
            } catch (RuntimeException e) {
                return Mono.error(e);
            }
        }
        // Ce que seul le serveur pose : effacé, quel que soit le corps.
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

    /** Le lieu et le type d'instance, puis les quotas de ressources, puis le coffre, la ligne et le cluster. */
    private Mono<DataStore> deploy(Tenant tenant, DataStore dataStore, DataStoreEngine engine) {
        DataStoreCredentials credentials = engine.newCredentials(dataStore);
        // Revue du 2026-11-14 : un moteur à compte UNIQUE (Neo4j Community) n'a pas de secret de lecture — son seul
        // compte est le superutilisateur, TENU sous le label d'écriture et remis sous /datastore/edit seulement.
        boolean single = engine.singleAccount(dataStore);
        return this.scheduler.prepare(tenant, dataStore)
                // ADR 0120 §3 : chaque réplique compte dans runs.cpu.max / runs.memory.max, refusé AVANT le coffre.
                .then(Mono.defer(() -> this.quotaGuard.admit(tenant, dataStore)))
                .then(Mono.defer(() -> single ? Mono.just(Optional.<Secret>empty())
                        : seal(tenant, readSecret(dataStore, credentials.read())).map(Optional::of)))
                .map(read -> read.map(Secret::getId).orElse(""))
                .flatMap(readSecretId -> Mono.defer(() -> seal(tenant, writeSecret(dataStore, credentials.write())))
                        .onErrorResume(e -> dropSecrets(tenant, dataStore, readSecretId, null).then(Mono.<Secret>error(e)))
                        // Le compte d'administration (OpenSearch, Neo4j Enterprise, Milvus), TENU lui aussi ; absent : aucun.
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
                                            // Le cluster a refusé : ni la ligne ni les secrets ne restent.
                                            .onErrorResume(e -> this.repository.deleteDataStore(tenant, dataStore.getId())
                                                    .onErrorResume(cleanup -> {
                                                        log.error("Magasin {} : ligne non retirée après l'échec du déploiement", dataStore.getId(), cleanup);
                                                        return Mono.empty();
                                                    })
                                                    .then(Mono.defer(() -> dropSecrets(tenant, dataStore, readId, writeId, adminId)))
                                                    .then(Mono.<DataStore>error(e))))
                                    // Certificat (public) et adresses posés par le déploiement : dans la ligne.
                                    .flatMap(deployed -> this.repository.updateDataStore(tenant, dataStore)
                                            .flatMap(d -> this.quotaManagerInputPort.incrementOrDecrementValueForQuota(tenant, Quotas.DATASTORES_MAX, 1)
                                                    .thenReturn(d))
                                            // Une étape APRÈS le déploiement échoue : la transaction annule la ligne, le
                                            // cluster et le coffre ne garderaient rien pour les retrouver.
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

    /** Le projet de rattachement : {@code project_id}, sinon le label {@code graal.systems/project}. */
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
     * Lecture seule, TENU ({@link HeldSecrets#DATASTORE_READ_LABEL}, revue du 2026-11-14) : scellé ordinaire avant, il
     * s'obtenait par {@code /secret/read} seul, sans {@code /datastore/read}. Remis par {@link #internalRunAccount} sous
     * {@code /datastore/read}, ouvert par graal-api pour l'inspection ; aucune copie dans la connexion gérée.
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

    /** Écriture, TENU ({@link HeldSecrets#DATASTORE_WRITE_LABEL}) : ni {@code /secret/read} ni {@code /secret/delete}. */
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

    /** Administration, TENU ({@link HeldSecrets#DATASTORE_ADMIN_LABEL}) : remis à personne, ouvert par graal-api seul. */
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

    /** Retire les secrets tenus du magasin ; un coffre qui refuse ne fait pas échouer l'appelant (journalisé). */
    private Mono<Void> dropSecrets(Tenant tenant, DataStore dataStore, String readId, String writeId, String adminId) {
        Mono<Void> read = StringUtils.isBlank(readId) ? Mono.empty() : Mono.defer(() -> this.secretManagerInputPort.internalDeleteHeldSecret(tenant, readId))
                .onErrorResume(e -> {
                    log.error("Magasin {} : secret de lecture non retiré ({})", dataStore.getId(), e.getClass().getSimpleName());
                    return Mono.empty();
                })
                .then();
        Mono<Void> write = StringUtils.isBlank(writeId) ? Mono.empty() : Mono.defer(() -> this.secretManagerInputPort.internalDeleteHeldSecret(tenant, writeId))
                .onErrorResume(e -> {
                    log.error("Magasin {} : secret tenu non retiré ({})", dataStore.getId(), e.getClass().getSimpleName());
                    return Mono.empty();
                })
                .then();
        Mono<Void> admin = StringUtils.isBlank(adminId) ? Mono.empty() : Mono.defer(() -> this.secretManagerInputPort.internalDeleteHeldSecret(tenant, adminId))
                .onErrorResume(e -> {
                    log.error("Magasin {} : secret d'administration non retiré ({})", dataStore.getId(), e.getClass().getSimpleName());
                    return Mono.empty();
                })
                .then();
        return read.then(write).then(admin);
    }

    private Mono<Void> undoDeployed(Tenant tenant, DataStore dataStore, String readId, String writeId, String adminId) {
        return this.scheduler.delete(tenant, dataStore, true)
                .onErrorResume(cleanup -> {
                    log.error("Magasin {} : objets du cluster non retirés après l'échec de la création", dataStore.getId(), cleanup);
                    return Mono.empty();
                })
                .then(Mono.defer(() -> dropSecrets(tenant, dataStore, readId, writeId, adminId)));
    }

    // ── Modification, échelle ───────────────────────────────────────────────────────────────────

    /**
     * PAS {@code @Transactional} (revue du 2026-11-14) : la descente d'échelle draine un membre et attend le départ de
     * son pod (jusqu'à 2 × {@code graal.datastore.scale-down.timeout}) — une transaction R2DBC ouverte autant de temps
     * tenait une connexion du pool et le verrou du locataire. Les gestes de cluster d'une descente passent d'abord, HORS
     * transaction ; puis une transaction COURTE écrit la ligne. La montée garde, elle, quota (verrou du locataire),
     * StatefulSet et ligne dans la même transaction courte : le patch d'un StatefulSet ne bloque pas.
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
     * ADR 0126 : après la création d'un magasin Ecphoria, {@code client_keys} et {@code external_clients} se modifient ;
     * {@code embedding} et {@code lexical_profile} jamais (les changer invaliderait l'index) : 400
     * {@code DATASTORE_OPTIONS_IMMUTABLE} qui dit pourquoi. Renvoie les options normalisées à poser, ou {@code null} quand
     * rien ne change côté accès (autre moteur, options absentes, mêmes clés et mêmes clients : aucun geste, aucun redémarrage).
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
     * Les clés clientes et les clients externes d'un magasin Ecphoria déjà créé : relit les trois clés générées (coffre, en
     * interne), puis demande au cluster de re-rendre le Secret des empreintes et la NetworkPolicy. 501 sans scheduler ou sans
     * ce geste pour le moteur ; 400 si le magasin n'est pas encore déployé. Vide quand {@code access} est {@code null}.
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
     * La nouvelle réplication, dans les bornes de la politique, puis la ligne ({@code save}). La montée d'un magasin EN
     * MARCHE passe le quota sur l'écart puis patche le StatefulSet, dans la transaction courte de la ligne ; la descente
     * (lot 9) fait ses gestes de cluster AVANT et HORS de toute transaction, puis la ligne en transaction courte. Pose la
     * réplication sur {@code current} seulement quand les gestes ont réussi.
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
                // Ecphoria : la composition du groupe Raft est posée au premier démarrage ; un nœud de plus serait un
                // magasin SÉPARÉ derrière le même Service. Mieux vaut refuser que de diviser les données.
                return Mono.error(new FeatureDisabledException("datastore." + current.getEngine() + ".scale-up"));
            }
            if (after < before) {
                // Gestes de cluster d'abord, hors transaction ; un échec laisse la ligne intacte (rejouer le PATCH reprend).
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

    /** Les transactions courtes de la modification (revue du 2026-11-14) ; absent des tests qui construisent ce gestionnaire à la main. */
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
     * La DESCENTE d'échelle (ADR 0120 §3, lot 9), derrière le drapeau d'exécution {@code graal.datastore.scale-down.enabled}
     * (faux : 501 {@code datastore.scale-down}) et pour un moteur qui sait retirer un membre (sinon 501
     * {@code datastore.<engine>.scale-down}). UN pas à la fois (400 sinon), magasin en marche (400 sinon) : drainage
     * propre au moteur sous le compte d'administration (Qdrant : la clé d'écriture) en TLS épinglé, StatefulSet − 1,
     * départ du pod attendu puis volume de l'ordinal retiré supprimé (sans quoi un vieil état de cluster reviendrait à
     * la montée suivante), enfin le membre oublié du cluster. Un échec en cours laisse la réplication inchangée : rejouer
     * le PATCH reprend (chaque étape est idempotente).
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
                .doOnSuccess(v -> log.info("Magasin {} : membre {} retiré ({} → {} réplicas)", current.getId(), ordinal, before, after));
    }

    private static DataStore copyWithReplicas(DataStore dataStore, int replicas) {
        DataStore copy = new DataStore();
        org.springframework.beans.BeanUtils.copyProperties(dataStore, copy);
        copy.setReplication(new DataStoreReplication(replicas, dataStore.wantedCopies()));
        return copy;
    }

    // ── Suppression, marche, arrêt ──────────────────────────────────────────────────────────────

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
                    log.warn("Magasin {} : connexion gérée non retirée ({})", dataStore.getId(), e.getClass().getSimpleName());
                    return Mono.empty();
                });
    }

    /** Toutes ses réplicas ; un magasin arrêté repasse le quota de ressources sous le verrou du locataire. */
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

    /** Zéro réplique, volumes gardés ; le magasin sort de la somme des quotas de ressources. */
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
                    // Les deux secrets sont TENUS (revue du 2026-11-14) : seul ce chemin les remet, après le droit de
                    // l'identité. Compte unique (Neo4j Community) : le secret d'écriture, sous /datastore/edit.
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

    /** La valeur d'un secret TENU du magasin, ouverte par graal-api seul ; vide si le secret n'existe pas ou n'est pas tenu. */
    private Mono<String> openHeld(Tenant tenant, String secretId) {
        return Mono.defer(() -> this.secretManagerInputPort.internalOpenHeldSecret(tenant, secretId))
                .map(s -> new String(Base64.getDecoder().decode(s.getData()), StandardCharsets.UTF_8));
    }

    /**
     * Les collections, index ou labels du magasin, lus par graal-api avec le secret de LECTURE (TENU, ouvert en interne :
     * lire le magasin n'exige pas de lire son secret, et la valeur ne sort pas de graal-api) en TLS épinglé sur SON
     * certificat ; Neo4j Community, à compte unique, avec ce compte en session {@code READ} (ADR 0120 §5). 501
     * {@code datastore.<engine>.inspect} pour un moteur qui ne le sait pas.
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
     * Une erreur de TRANSPORT vers le magasin (connexion refusée, délai, TLS, réponse coupée) : la sienne ou une de ses
     * causes est une {@link java.io.IOException} (dont celle que porte une erreur de requête d'un client web) ou une
     * {@link java.util.concurrent.TimeoutException}. Une erreur déjà nommée
     * ({@link graal.systems.core.InternalException} : 400, 501…) n'en est jamais une.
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
     * 502 {@code DATASTORE_UNREACHABLE} (ADR 0120, 2026-11-16 ; avant : 500 anonyme, relevé par le banc de bout en bout du
     * 2026-11-14). Le message nomme le magasin et le type d'erreur, jamais l'hôte, le port ni le secret ; la cause entière
     * part au journal.
     */
    private static graal.systems.core.BadGatewayException unreachable(DataStore dataStore, Throwable error) {
        log.warn("inspection of the data store {} failed in transport", dataStore.getId(), error);
        return StandardErrorCodes.DATASTORE_UNREACHABLE.badGateway(dataStore.getId(), error.getClass().getSimpleName());
    }
}
