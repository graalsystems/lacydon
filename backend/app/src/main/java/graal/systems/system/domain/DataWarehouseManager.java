package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.opencsv.CSVParser;
import com.opencsv.CSVParserBuilder;
import com.opencsv.CSVReader;
import com.opencsv.CSVReaderBuilder;
import graal.systems.system.Table;
import graal.systems.system.*;
import graal.systems.system.adapter.*;
import graal.systems.system.domain.sql.ReadOnlySqlClassifier;
import graal.systems.system.port.DataWarehouseManagerInputPort;
import graal.systems.system.port.QuotaManagerInputPort;
import graal.systems.system.port.SecretManagerInputPort;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.CommonRoles;
import graal.systems.security.rbac.RbacService;
import graal.systems.common.SharedPublicUrlsUtils;
import graal.systems.core.*;
import graal.systems.core.date.InstantFactory;
import lombok.RequiredArgsConstructor;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.RandomStringUtils;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.stream.Collectors;

import static graal.systems.system.domain.EventManager.computeUsageForDuration;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class DataWarehouseManager implements DataWarehouseManagerInputPort {

    public static final String MANAGED = "managed";
    public static final String EXTERNAL = "external";
    public static final String UNKNOWN = "unknown";

    private final DataWarehouseRepositoryAdapter dataWarehouseRepositoryAdapter;
    private final InstantFactory instantFactory;
    private final SearchOperationAdapter searchOperationAdapter;
    private final QuotaManagerInputPort quotaManagerInputPort;
    private final DataWarehouseSchedulerAdapter dataWarehouseSchedulerAdapter;
    private final RbacService rbacService;

    /** @see #checkPaymentMethodAndCosts */
    @Setter
    @Value("${graal.billing.payment-method-gate.enabled:false}")
    private boolean paymentMethodGateEnabled;
    private final SharedPublicUrlsUtils sharedPublicUrlsUtils;
    private final UsageRepositoryAdapter usageRepositoryAdapter;
    private final SecretManagerInputPort secretManagerInputPort;
    private final ChangeRepositoryAdapter changeRepositoryAdapter;
    private final PaymentMethodRepositoryAdapter paymentMethodRepositoryAdapter;
    private final FirewallRegistryAdapter firewallRegistryAdapter;
    private final DataWarehouseSqlAdapter dataWarehouseSqlAdapter;

    /** Plafond de lignes d'une page de résultat ({@code limit} au contrat). */
    @Setter
    @Value("${graal.datawarehouse.query.max-rows:1000}")
    private int maxRows = 1000;

    /** Origine de l'émetteur de l'identité système (lecture du secret d'un moteur externe). */
    @Setter
    @Value("${keycloak.issuers:}")
    private String issuerOrigin;

    public static final int DEFAULT_QUERY_LIMIT = 100;

    /** La fonction que nomme le 501 d'un entrepôt Starburst (création, requête). */
    public static final String STARBURST_FEATURE = "datawarehouse.starburst";

    /**
     * Un entrepôt {@code trino} SANS moteur dédié : un schéma du Trino de la PLATEFORME (D-O12). Depuis l'ADR 0100
     * (lot 2), un {@code trino} créé avec une infrastructure est un Trino DÉDIÉ ({@link DataWarehouseEngines}).
     */
    static boolean isPlatformTrino(DataWarehouse dataWarehouse) {
        return DataWarehouseEngines.isPlatformTrino(dataWarehouse);
    }

    /** Un Trino dédié ou un Starburst, déployé par graal dans le namespace du locataire (ADR 0100, lot 2). */
    static boolean isDedicatedSqlEngine(DataWarehouse dataWarehouse) {
        return DataWarehouseEngines.isDedicatedSqlEngine(dataWarehouse);
    }

    /** La fonction que nomme le 501 d'un Trino dédié quand son déploiement n'est pas câblé. */
    public static final String DEDICATED_TRINO_FEATURE = "datawarehouse.trino-dedicated";

    /**
     * La fonction que nomme le 501 d'un {@code trino} géré créé SANS infrastructure (ADR 0104, lot 1) : il n'y a plus
     * de Trino de la plateforme, un Trino est dédié et instancié par le client. Les schémas existants restent lisibles,
     * interrogeables et supprimables jusqu'à leur migration (lot 3).
     */
    public static final String PLATFORM_TRINO_FEATURE = "datawarehouse.trino-platform";

    static boolean isStarburst(DataWarehouse dataWarehouse) {
        return dataWarehouse.getOptions() instanceof StarburstOptions;
    }

    @Override
    public Flux<Table> findTablesForDataWarehouse(Tenant tenant, DataWarehouse dataWarehouse) {
        if (isStarburst(dataWarehouse) && !isDedicatedSqlEngine(dataWarehouse)) {
            // Un Starburst du legacy (URL publique, Ingress) : il n'en existe plus aucun chemin (dette 53).
            return Flux.error(new FeatureDisabledException(STARBURST_FEATURE));
        }
        String missing = this.dataWarehouseSqlAdapter.missingFeature(dataWarehouse);
        if (missing != null) {
            return Flux.error(new FeatureDisabledException(missing));
        }
        return engineSecret(tenant, dataWarehouse)
                .map(Optional::of)
                .defaultIfEmpty(Optional.empty())
                .flatMapMany(password -> this.dataWarehouseSqlAdapter.findTables(tenant, dataWarehouse, password.orElse(null)))
                .onErrorResume(e -> startingInsteadOf(tenant, dataWarehouse, e).flatMapMany(Flux::error));
    }

    /** Ce que le client conseille d'attendre avant de rejouer une requête refusée parce que le moteur démarre. */
    static final int STARTING_RETRY_AFTER_SECONDS = 10;

    /** Les échecs d'un moteur dédié qui, pendant son démarrage, ne disent rien de la requête. */
    private static final java.util.Set<String> ENGINE_FAILURES_WHILE_STARTING = java.util.Set.of(
            StandardErrorCodes.DATAWAREHOUSE_QUERY_FAILED.getCode(), StandardErrorCodes.DATAWAREHOUSE_UNAVAILABLE.getCode());

    /**
     * Mesuré sur dev le 2026-10-31 : dans les PREMIÈRES secondes après {@code POST …/start}, avant que le pod du
     * coordinateur existe (connexion refusée, Service sans endpoint), la requête échouait en 400
     * {@code DATAWAREHOUSE_QUERY_FAILED} alors que l'entrepôt était déjà « starting ». L'adaptateur SQL ne peut pas le
     * savoir ({@code /v1/info} ne répond pas non plus) ; le cluster, si. Après un échec ordinaire ({@code QUERY_FAILED},
     * {@code UNAVAILABLE}) d'un moteur DÉDIÉ, on relit son état : « starting » → 503 {@code DATAWAREHOUSE_STARTING} +
     * {@code Retry-After}, comme le démarrage vu par {@code /v1/info} (#484). Sinon, l'échec tel quel (une requête fausse
     * sur un moteur démarré reste un 400). L'état n'est lu qu'APRÈS un échec : aucun coût sur le chemin heureux.
     */
    Mono<Throwable> startingInsteadOf(Tenant tenant, DataWarehouse dataWarehouse, Throwable e) {
        if (!isDedicatedSqlEngine(dataWarehouse) || this.managedSqlEngineSchedulerAdapter == null
                || e instanceof ServiceUnavailableException
                || !(e instanceof InternalException ie) || ie.getError() == null
                || !ENGINE_FAILURES_WHILE_STARTING.contains(ie.getError().getCode())) {
            return Mono.just(e);
        }
        return Mono.defer(() -> this.managedSqlEngineSchedulerAdapter.findStatus(tenant, dataWarehouse))
                .onErrorReturn(UNKNOWN)
                .defaultIfEmpty(UNKNOWN)
                .map(status -> {
                    if (!"starting".equals(status)) {
                        return e;
                    }
                    log.info("Data warehouse {} is starting: query refused with 503 ({})", dataWarehouse.getId(), e.getMessage());
                    return new ServiceUnavailableException(
                            StandardErrorCodes.DATAWAREHOUSE_STARTING.getError(dataWarehouse.getId(), STARTING_RETRY_AFTER_SECONDS),
                            STARTING_RETRY_AFTER_SECONDS);
                });
    }

    /**
     * {@code POST /datawarehouses/{id}/queries} (ADR 0020 §5) : une instruction de LECTURE, une page de
     * résultat. Sous {@code /datawarehouse/read} sur l'entrepôt — le droit de le lire est le droit de
     * l'interroger. Le secret d'un moteur externe est ouvert sous l'identité SYSTÈME : lire un
     * entrepôt n'exige pas de pouvoir lire son mot de passe, et il ne quitte jamais le serveur.
     */
    @Override
    public Mono<DataWarehouseQueryResult> queryDataWarehouse(Tenant tenant, DataWarehouse dataWarehouse, DataWarehouseQuery query) {
        return Mono.defer(() -> {
            int size = query.getLimit() == null ? Math.min(DEFAULT_QUERY_LIMIT, this.maxRows) : query.getLimit();
            if (size < 1 || size > this.maxRows) {
                return Mono.error(StandardErrorCodes.DATAWAREHOUSE_QUERY_INVALID.wrapAsException("limit must be between 1 and " + this.maxRows));
            }
            int page = query.getPage() == null ? 0 : query.getPage();
            if (page < 0) {
                return Mono.error(StandardErrorCodes.DATAWAREHOUSE_QUERY_INVALID.wrapAsException("page must be positive"));
            }
            SqlStatement statement = ReadOnlySqlClassifier.classify(query.getSql());
            return this.rbacService.doIfPermission(tenant, CommonActions.DATAWAREHOUSE, dataWarehouse.getId(), CommonActions.DATAWAREHOUSE_READ,
                    Mono.defer(() -> {
                        if (isStarburst(dataWarehouse) && !isDedicatedSqlEngine(dataWarehouse)) {
                            return Mono.error(new FeatureDisabledException("datawarehouse.starburst"));
                        }
                        String missing = this.dataWarehouseSqlAdapter.missingFeature(dataWarehouse);
                        if (missing != null) {
                            return Mono.error(new FeatureDisabledException(missing));
                        }
                        Mono<DataWarehouseQueryResult> run = engineSecret(tenant, dataWarehouse)
                                .map(Optional::of)
                                .defaultIfEmpty(Optional.empty())
                                .flatMap(password -> this.dataWarehouseSqlAdapter.query(tenant, dataWarehouse, password.orElse(null), statement, page, size))
                                .onErrorResume(e -> startingInsteadOf(tenant, dataWarehouse, e).flatMap(Mono::error));
                        return DataWarehouseEngines.isDedicatedTrino(dataWarehouse) ? ifLakeReader(tenant, run) : run;
                    }));
        });
    }

    /**
     * Un Trino dédié lit le lac (catalogue {@code iceberg}) sous le principal DU MOTEUR, pas sous celui de l'appelant :
     * {@code /datawarehouse/read} ne dit rien du droit de lire les tables. Le droit de l'appelant sur le catalogue du
     * locataire ({@code /catalog/read}) est donc exigé AVANT toute requête (ADR 0113) ; sans lui, 403.
     */
    Mono<DataWarehouseQueryResult> ifLakeReader(Tenant tenant, Mono<DataWarehouseQueryResult> run) {
        return this.rbacService.doIfPermission(tenant, CommonActions.TENANT, tenant.getId(), CommonActions.CATALOG_READ, run);
    }

    /** Le mot de passe d'un moteur EXTERNE, ouvert sous l'identité système ; vide pour Trino. */
    private Mono<Secret> engineSecret(Tenant tenant, DataWarehouse dataWarehouse) {
        if (isPlatformTrino(dataWarehouse) || StringUtils.isBlank(dataWarehouse.getPassword())) {
            return Mono.empty();
        }
        return SystemAuthentications.runAsSystem(
                this.secretManagerInputPort.findSecretById(tenant, dataWarehouse.getPassword()),
                tenant.getId(), this.issuerOrigin);
    }

    @Override
    public Mono<Page<DataWarehouse>> findDataWarehouses(Tenant tenant, Pageable pageable) {
        return this.dataWarehouseRepositoryAdapter.findDataWarehouses(tenant, pageable)
                .flatMap(i -> Flux.fromIterable(i.getContent())
                        .filterWhen(b -> this.rbacService.hasPermission(tenant, b, CommonActions.DATAWAREHOUSE_READ))
                        .collectList()
                        .map(r -> new PageImpl<>(r, i.getPageable(), i.getTotalElements())));
    }

    /**
     * Le Trino du locataire (ADR 0104, lot 2, D3) : le PLUS ANCIEN Trino dédié dont l'état est {@code running} (un moteur
     * qui démarre, arrêté ou injoignable est écarté), parmi ceux que l'appelant peut lire. Vide s'il n'y en a pas.
     * Il sert l'éditeur SQL du lac, la sortie {@code table} des jobs SQL, l'aperçu du catalogue, l'assistant et MCP.
     */
    @Override
    public Mono<DataWarehouse> findTenantTrino(Tenant tenant) {
        return findDataWarehouses(tenant, org.springframework.data.domain.PageRequest.of(0, 200))
                .flatMapMany(page -> Flux.fromIterable(DataWarehouseEngines.tenantTrinoCandidates(page.getContent())))
                .concatMap(candidate -> withStatus(tenant, candidate).onErrorResume(e -> Mono.empty()))
                .filter(candidate -> "running".equals(candidate.getStatus()))
                .next();
    }

    /** Délai d'attente de l'état d'UN entrepôt dans la liste ; au-delà, {@code unknown}. */
    @Setter
    @Value("${graal.datawarehouse.list.status-timeout-ms:2000}")
    private long listStatusTimeoutMs = 2000;

    /** Budget de la page entière : passé ce délai, les états pas encore lus valent {@code unknown}. */
    @Setter
    @Value("${graal.datawarehouse.list.status-budget-ms:4000}")
    private long listStatusBudgetMs = 4000;

    /** États lus en même temps pour une page (un appel au cluster du locataire chacun). */
    @Setter
    @Value("${graal.datawarehouse.list.status-concurrency:8}")
    private int listStatusConcurrency = 8;

    /**
     * {@code GET /datawarehouses} : la page, avec l'état de chaque entrepôt calculé comme au détail ({@link #withStatus}).
     * Mesuré sur dev le 2026-11-04 : la liste rendait {@code status: null} pour une base gérée « running » au détail (la
     * console affichait « Inconnu »). Les lectures du cluster partent en parallèle (au plus {@code listStatusConcurrency},
     * ordre de la page gardé), chacune bornée par {@code listStatusTimeoutMs} et toutes par {@code listStatusBudgetMs} :
     * une infrastructure injoignable rend {@code unknown}, jamais une liste bloquée ni un 500. Pas de cache : aucun
     * cache d'état n'existe, et un cache ferait diverger la liste du détail après un start/stop. Les ponts internes
     * ({@code CatalogBridges}, {@code AiBridges}) gardent {@link #findDataWarehouses}, sans appel au cluster.
     */
    @Override
    public Mono<Page<DataWarehouse>> findDataWarehousesWithStatus(Tenant tenant, Pageable pageable) {
        return findDataWarehouses(tenant, pageable)
                .flatMap(page -> {
                    long deadline = System.nanoTime() + Duration.ofMillis(this.listStatusBudgetMs).toNanos();
                    return Flux.fromIterable(page.getContent())
                            .flatMapSequential(dataWarehouse -> listedWithStatus(tenant, dataWarehouse, deadline),
                                    Math.max(1, this.listStatusConcurrency))
                            .collectList()
                            .map(r -> (Page<DataWarehouse>) new PageImpl<>(r, page.getPageable(), page.getTotalElements()));
                });
    }

    /** L'état d'un entrepôt de la liste : celui du détail, ou {@code unknown} si l'infrastructure ne répond pas à temps. */
    private Mono<DataWarehouse> listedWithStatus(Tenant tenant, DataWarehouse dataWarehouse, long deadline) {
        if (!statusFromInfrastructure(dataWarehouse)) {
            // Schéma du Trino de la plateforme, adaptateur absent, entrepôt externe : rien à attendre.
            return withStatus(tenant, dataWarehouse);
        }
        return Mono.defer(() -> {
                    long remaining = deadline - System.nanoTime();
                    if (remaining <= 0) {
                        return Mono.error(new java.util.concurrent.TimeoutException("list status budget spent"));
                    }
                    return withStatus(tenant, dataWarehouse)
                            .timeout(Duration.ofNanos(Math.min(remaining, Duration.ofMillis(this.listStatusTimeoutMs).toNanos())));
                })
                .onErrorResume(e -> {
                    log.debug("Data warehouse {}: status unreadable in the list ({})", dataWarehouse.getId(), e.toString());
                    dataWarehouse.setStatus(UNKNOWN);
                    return Mono.just(dataWarehouse);
                })
                .switchIfEmpty(Mono.fromSupplier(() -> {
                    dataWarehouse.setStatus(UNKNOWN);
                    return dataWarehouse;
                }));
    }

    /** L'état se lit dans le cluster du locataire : base gérée, moteur dédié, entrepôt géré du legacy. */
    private boolean statusFromInfrastructure(DataWarehouse dataWarehouse) {
        if (MANAGED.equals(dataWarehouse.getType()) && isPlatformTrino(dataWarehouse)) {
            return false;
        }
        if (isDedicatedSqlEngine(dataWarehouse)) {
            return this.managedSqlEngineSchedulerAdapter != null;
        }
        if (isManagedDatabase(dataWarehouse)) {
            return this.managedDatabaseSchedulerAdapter != null;
        }
        return MANAGED.equals(dataWarehouse.getType());
    }

    @Override
    public Mono<DataWarehouse> findDataWarehouseById(Tenant tenant, String id) {
        return this.rbacService.doIfPermission(tenant, CommonActions.DATAWAREHOUSE, id, CommonActions.DATAWAREHOUSE_READ,
                this.dataWarehouseRepositoryAdapter.findDataWarehouseById(tenant, id)
                        .flatMap(dataWarehouse -> withStatus(tenant, dataWarehouse)));
    }

    /** L'état (et l'URL publique d'un entrepôt géré du legacy) : la MÊME règle pour le détail et la liste. */
    private Mono<DataWarehouse> withStatus(Tenant tenant, DataWarehouse dataWarehouse) {
        if (MANAGED.equals(dataWarehouse.getType()) && isPlatformTrino(dataWarehouse)) {
            // Un schéma du Trino de la plateforme : ni pod, ni URL publique.
            dataWarehouse.setStatus(this.dataWarehouseSqlAdapter.isTrinoConfigured() ? "running" : "unavailable");
            return Mono.just(dataWarehouse);
        }
        if (isDedicatedSqlEngine(dataWarehouse)) {
            // L'état du coordinateur ; ni URL publique (aucun Ingress), ni mot de passe.
            if (this.managedSqlEngineSchedulerAdapter == null) {
                dataWarehouse.setStatus("unavailable");
                return Mono.just(dataWarehouse);
            }
            // 2026-10-30 : « running » pour Kubernetes (sonde httpGet /v1/info) n'est pas « démarré »
            // pour le moteur : tant que /v1/info dit "starting":true, l'entrepôt reste « starting ».
            return this.managedSqlEngineSchedulerAdapter.findStatus(tenant, dataWarehouse)
                    .flatMap(s -> !"running".equals(s) ? Mono.just(s)
                            : Mono.defer(() -> this.dataWarehouseSqlAdapter.engineStarting(dataWarehouse))
                            .onErrorReturn(false)
                            .defaultIfEmpty(false)
                            .map(starting -> starting ? "starting" : s))
                    .map(s -> {
                        dataWarehouse.setStatus(s);
                        return dataWarehouse;
                    });
        }
        if (isManagedDatabase(dataWarehouse)) {
            // L'état du StatefulSet ; ni URL publique (rien n'est exposé hors du cluster), ni mot de passe.
            if (this.managedDatabaseSchedulerAdapter == null) {
                dataWarehouse.setStatus("unavailable");
                return Mono.just(dataWarehouse);
            }
            return this.managedDatabaseSchedulerAdapter.findStatus(tenant, dataWarehouse)
                    .map(s -> {
                        dataWarehouse.setStatus(s);
                        return dataWarehouse;
                    });
        }
        if (MANAGED.equals(dataWarehouse.getType())) {
            return this.dataWarehouseSchedulerAdapter.findStatus(tenant, dataWarehouse)
                    .map(s -> {
                        dataWarehouse.setStatus(s);
                        dataWarehouse.setPublicUrl(this.sharedPublicUrlsUtils.getUrlFromInfrastructureWithPrefix(tenant.getId(), dataWarehouse.getInfrastructureId(), dataWarehouse.getId()));
                        return dataWarehouse;
                    });
        }
        return Mono.just(dataWarehouse);
    }

    @Override
    public Mono<Page<Change>> findChangesForDataWarehouse(Tenant tenant, DataWarehouse dataWarehouse, Pageable pageable) {
        return this.changeRepositoryAdapter.findChanges(tenant, dataWarehouse, pageable);
    }

    @Override
    public Mono<DataWarehouse> createChangesForDataWarehouse(Tenant tenant, DataWarehouse dataWarehouse, Flux<Blob> files) {
        // Audit du 2026-10-02 (lot A) : le handler n'avait vérifié que la LECTURE de l'entrepôt
        // (findDataWarehouseById) ; écrire ses changements exige l'édition.
        return this.rbacService.doIfPermission(tenant, CommonActions.DATAWAREHOUSE, dataWarehouse.getId(),
                CommonActions.DATAWAREHOUSE_EDIT, Mono.defer(() -> internalCreateChanges(tenant, dataWarehouse, files)));
    }

    private Mono<DataWarehouse> internalCreateChanges(Tenant tenant, DataWarehouse dataWarehouse, Flux<Blob> files) {
        return files
                .flatMap(blob -> {

                            log.debug("Using CSV file {}", blob.getMetadata());

                            PipedOutputStream osPipe = new PipedOutputStream();
                            PipedInputStream isPipe;
                            try {
                                isPipe = new PipedInputStream(osPipe);
                                DataBufferUtils.write(blob.toDataBuffer(), osPipe)
                                        .subscribeOn(Schedulers.boundedElastic())
                                        .doOnComplete(() -> {
                                            try {
                                                osPipe.close();
                                            } catch (IOException ignored) {
                                            }
                                        })
                                        .subscribe(DataBufferUtils.releaseConsumer());
                            } catch (IOException e) {
                                throw new RuntimeException(e);
                            }

                            List<Change> changes = new ArrayList<>();

                            CSVParser csvParser = new CSVParserBuilder().withSeparator('|').build();
                            try (CSVReader reader = new CSVReaderBuilder(
                                    new InputStreamReader(isPipe))
                                    .withCSVParser(csvParser)
                                    .withSkipLines(2) // skip the 2 lines
                                    .build()) {
                                List<String[]> r = reader.readAll();
                                // "ID","AUTHOR","FILENAME","DATEEXECUTED","ORDEREXECUTED","EXECTYPE","MD5SUM","DESCRIPTION","COMMENTS","TAG","LIQUIBASE","CONTEXTS","LABELS","DEPLOYMENT_ID"
                                //"createTable-example","liquibase-docs","src/test/resources/db.changelog.xml","2020-04-12T11:51:43.178","2","EXECUTED","8:49e8eb557129b33d282c4ad2fdc5d4d9","createTable tableName=person",,"","3.8.9","()","","6688703163"
                                // AUTHOR,COMMENTS,CONTEXTS,DATEEXECUTED,DEPLOYMENT_ID,DESCRIPTION,EXECTYPE,FILENAME,ID,LABELS,LIQUIBASE,MD5SUM,ORDEREXECUTED,TAG
                                r.forEach(x -> {
                                    if (x.length == 15) {
                                        Change change = new Change();
                                        change.setId(clean(x[8]));
                                        change.setAuthor(clean(x[0]));
                                        change.setFilename(clean(x[7]));
                                        change.setExecuted(parse(clean(x[3])));
                                        String order = clean(x[12]);
                                        change.setOrder(order != null ? Integer.valueOf(order) : null);
                                        change.setType(clean(x[6]));
                                        change.setHash(clean(x[11]));
                                        change.setDescription(clean(x[5]));
                                        change.setComments(clean(x[1]));
                                        change.setTag(clean(x[13]));
                                        changes.add(change);
                                    } else {
                                        log.warn("Received wrong log: {}", Arrays.toString(x));
                                    }
                                });
                            } catch (Exception e) {
                                throw new RuntimeException(e);
                            }

                            return this.changeRepositoryAdapter.addChanges(tenant, dataWarehouse, changes);
                        }
                )
                .collectList()
                .thenReturn(dataWarehouse);
    }

    protected static Instant parse(String clean) {
        return LocalDateTime.parse(
                clean.replace(" ", "T")  // Replace SPACE in middle with `T` to comply with ISO 8601 standard format.
        ).toInstant(ZoneOffset.UTC);
//        DateTimeFormatter dateTimeFormatter = DateTimeFormatter.ofPattern("YYYY-MM-dd HH:mm:ss.SSSSSS").withZone(ZoneId.systemDefault());
//        return Instant.from(dateTimeFormatter.parse(clean));
    }

    protected static String clean(String x) {
        if (StringUtils.isBlank(x) || " null ".equals(x)) {
            return null;
        }
        return x.trim();
    }

    /**
     * Garde du moyen de paiement — S3, correctif obligatoire du plan ({@code docs/plan-relance.md}
     * §2 : « gate moyen de paiement desactive par config dans JobManager, vers la l.308 »).
     *
     * <p>Le legacy exigeait un moyen de paiement valide avant CHAQUE lancement de run, sans
     * aucun interrupteur : {@code findFavoriteOrRandomValidPaymentMethod} vide ⇒
     * {@code NO_VALID_PAYMENT_METHOD}. Le perimetre v1 supprime Stripe et la facturation ; le
     * seul adaptateur restant est un client Feign en boucle sur soi-meme. En l'etat, tout run
     * echouait — la garde n'etait pas « desactivee par config », elle etait <strong>armee sans
     * moyen de la desarmer</strong>, sur une fonction qui n'existe plus.</p>
     *
     * <p>Elle devient donc un drapeau explicite, <strong>a {@code false} par defaut</strong>,
     * comme le reste du tableau de {@code backend/FLAGS.md}. Le jour ou la facturation revient,
     * une ligne de configuration la rearme, et le code du controle n'a pas bouge.</p>
     */
    protected Mono<Boolean> checkPaymentMethodAndCosts(Tenant tenant, DataWarehouse dataWarehouse) {
        if (!this.paymentMethodGateEnabled) {
            return Mono.just(true);
        }
        if (MANAGED.equals(dataWarehouse.getType())) {
            return this.paymentMethodRepositoryAdapter.findFavoriteOrRandomValidPaymentMethod(tenant)
                    .map(pm -> {
                        log.debug("Using payment method {}", pm);
                        return Boolean.TRUE;
                    })
                    .switchIfEmpty(Mono.error(StandardErrorCodes.NO_VALID_PAYMENT_METHOD.wrapAsException()));
        }
        return Mono.just(true);
    }

    /**
     * {@code @Transactional} (ADR 0100 §4) : un entrepôt géré passe les quotas de ressources sous le verrou du locataire
     * ({@link DataWarehouseQuotaGuard}), tenu jusqu'au commit de la ligne qui le fait compter.
     */
    @Override
    @org.springframework.transaction.annotation.Transactional
    public Mono<DataWarehouse> createDataWarehouse(Tenant tenant, DataWarehouse dataWarehouse) {
        if (dataWarehouse.getOptions() == null) {
            return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("options"));
        }
        // Ce que seul le serveur pose sur un moteur dédié (hôte, port, certificat) : effacé sur TOUT trino ou starburst
        // écrit par un appelant, quel que soit son type (revue de sécurité de #439) ; le déploiement le repose.
        DataWarehouseEngines.clearServerFields(dataWarehouse);
        // ADR 0100, lot 2 : un Trino AVEC infrastructure, ou un Starburst, est un moteur DÉDIÉ dans le namespace d'une
        // infrastructure fiable du locataire. ADR 0104, lot 1 : un Trino géré SANS infrastructure n'est plus un schéma du
        // Trino de la plateforme, c'est un 501 nommé (plus bas), avant tout appel au moteur et toute écriture.
        boolean dedicated = MANAGED.equals(dataWarehouse.getType())
                && (dataWarehouse.getOptions() instanceof StarburstOptions
                || dataWarehouse.getOptions() instanceof TrinoOptions && StringUtils.isNotBlank(dataWarehouse.getInfrastructureId()));
        if (MANAGED.equals(dataWarehouse.getType())) {
            String version;
            if (dataWarehouse.getOptions() instanceof TrinoOptions && !dedicated) {
                // ADR 0104 (amende D-O12 et ADR 0020 §3) : plus de schéma créé dans le Trino de la plateforme, qu'il soit
                // déployé ou non. Rien n'est lu, écrit ni provisionné : ni Trino, ni Polaris, ni la base.
                return Mono.error(new FeatureDisabledException(PLATFORM_TRINO_FEATURE));
            } else if (dataWarehouse.getOptions() instanceof TrinoOptions) {
                if (this.managedSqlEngineSchedulerAdapter == null) {
                    return Mono.error(new FeatureDisabledException(DEDICATED_TRINO_FEATURE));
                }
                version = UNKNOWN;
            } else if (isAdoptedCluster(dataWarehouse)) {
                // ADR 0119 : un cluster Zalando existant repris en géré (standby). 501 tant que le drapeau est coupé.
                if (!this.adoptedClusterEnabled || this.managedDatabaseSchedulerAdapter == null) {
                    return Mono.error(new FeatureDisabledException(ADOPTED_CLUSTER_FEATURE));
                }
                if (StringUtils.isBlank(dataWarehouse.getInfrastructureId())) {
                    return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("infrastructure_id"));
                }
                version = UNKNOWN;
            } else if (isManagedDatabase(dataWarehouse)) {
                // ADR 0100 : postgresql, mysql, mariadb déployés dans le namespace d'une infrastructure FIABLE.
                if (this.managedDatabaseSchedulerAdapter == null) {
                    return Mono.error(new FeatureDisabledException(MANAGED_DATABASE_FEATURE));
                }
                if (StringUtils.isBlank(dataWarehouse.getInfrastructureId())) {
                    return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("infrastructure_id"));
                }
                version = UNKNOWN;
            } else if (dataWarehouse.getOptions() instanceof StarburstOptions) {
                // Starburst (ADR 0100, lot 2) : 501 tant que les trois conditions vérifiées au démarrage ne tiennent pas
                // (image par le proxy Harbor du registre Starburst, licence fournie par l'exploitant, aucun proxy de
                // metastore tiré de docker.io) — dette 53. Le déploiement legacy (graal-run, proxy docker.io) est mort.
                if (this.managedSqlEngineSchedulerAdapter == null || this.managedSqlEngineSchedulerAdapter.starburstUnavailable() != null) {
                    return Mono.error(new FeatureDisabledException(STARBURST_FEATURE));
                }
                if (StringUtils.isBlank(dataWarehouse.getInfrastructureId())) {
                    return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("infrastructure_id"));
                }
                version = UNKNOWN;
            } else {
                return Mono.error(StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException("unsupported type " + dataWarehouse.getOptions().getClass()));
            }
            dataWarehouse.setVersion(version);
        } else if (EXTERNAL.equals(dataWarehouse.getType())) {
            // Pilote JDBC introuvable (DB2 sans le jar fourni par l'exploitant, ADR 0094) : 501 nommé, pas un 500.
            String missing = this.dataWarehouseSqlAdapter.missingFeature(dataWarehouse);
            if (missing != null) {
                return Mono.error(new FeatureDisabledException(missing));
            }
            dataWarehouse.setVersion(UNKNOWN);
        } else {
            return Mono.error(StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException("unsupported type " + dataWarehouse.getType()));
        }

        return
                ReactiveSecurityContextHolder.getContext()
                        .map(SecurityContext::getAuthentication)
                        .flatMap(a ->
                                // ADR 0096 : /datawarehouse/create sur le locataire pour un entrepôt géré ; sur le
                                // locataire ou sur le projet rattaché pour une base externe déclarée ; /project/edit
                                // pour le rattacher.
                                DataResourceRights.doIfCanCreate(this.rbacService, tenant, CommonActions.DATAWAREHOUSE_CREATE,
                                                MANAGED.equals(dataWarehouse.getType()), dataWarehouse.getLabels(),
                                                Mono.zip(
                                                                // ADR 0083, L0 : labels de l'utilisateur contrôlés après le droit.
                                                                UserLabels.verify(dataWarehouse.getMetadata(), StandardErrorCodes.DATAWAREHOUSE_INVALID)
                                                                        .then(checkPaymentMethodAndCosts(tenant, dataWarehouse)),
                                                                fetchFirewallRules(tenant, dataWarehouse)
                                                        )
                                                        .flatMap(t2 ->
                                                                this.quotaManagerInputPort.canUpdateQuota(tenant, Quotas.DATAWAREHOUSES_MAX, 1)
                                                                        .flatMap(b -> {
                                                                            if (b.getT1()) {
                                                                                Instant now = this.instantFactory.now();
                                                                                dataWarehouse.setUpdated(now);
                                                                                dataWarehouse.setCreated(now);
                                                                                if (dataWarehouse.getMetadata() == null) {
                                                                                    dataWarehouse.setMetadata(new Metadata());
                                                                                }
                                                                                dataWarehouse.setId(UUID.randomUUID().toString());

                                                                                InternalAuthentication authentication = (InternalAuthentication) a;
                                                                                if (AuthenticationType.USER.equals(authentication.getType())) {
                                                                                    dataWarehouse.setOwner(authentication.getUser().getId());
                                                                                } else if (AuthenticationType.CLIENT.equals(authentication.getType()) && StringUtils.isBlank(dataWarehouse.getOwner())) {
                                                                                    return Mono.error(StandardErrorCodes.MISSING_OWNER.wrapAsException());
                                                                                }

                                                                                if (dedicated) {
                                                                                    return createDedicatedSqlEngine(tenant, dataWarehouse);
                                                                                } else if (isAdoptedCluster(dataWarehouse)) {
                                                                                    return createAdoptedDatabase(tenant, dataWarehouse);
                                                                                } else if (MANAGED.equals(dataWarehouse.getType()) && isManagedDatabase(dataWarehouse)) {
                                                                                    return createManagedDatabase(tenant, dataWarehouse);
                                                                                } else if (MANAGED.equals(dataWarehouse.getType())) {
                                                                                    // Create secret for admin password
                                                                                    Secret adminPassword = new Secret();
                                                                                    adminPassword.setDescription("Admin password for managed datawarehouse " + dataWarehouse.getName());
                                                                                    adminPassword.setName("Admin password for managed datawarehouse " + dataWarehouse.getName());
                                                                                    adminPassword.setLabels(Map.of("datawarehouse", dataWarehouse.getId()));
                                                                                    String rawAdminPassword = RandomStringUtils.randomAlphabetic(60);
                                                                                    String b64AdminPassword = Base64.getEncoder().encodeToString(rawAdminPassword.getBytes(StandardCharsets.UTF_8));
                                                                                    adminPassword.setData(b64AdminPassword);

                                                                                    // Create username for admin
                                                                                    String rawAdminUsername = RandomStringUtils.randomAlphabetic(60);
                                                                                    dataWarehouse.setUsername(rawAdminUsername);

                                                                                    // Prepare firewall rules
                                                                                    List<FirewallRule> firewallRules = t2.getT2().stream()
                                                                                            .filter(firewallRule -> "egress".equalsIgnoreCase(firewallRule.getType()))
                                                                                            .collect(Collectors.toList());
                                                                                    //firewallRules.addAll(publicIpRanges); // TODO

                                                                                    return companionSecret(tenant, adminPassword)
                                                                                            .flatMap(s -> {
                                                                                                dataWarehouse.setPassword(s.getId());
                                                                                                return this.dataWarehouseRepositoryAdapter.createDataWarehouse(tenant, dataWarehouse)
                                                                                                        .onErrorStop()
                                                                                                        .flatMap(dataWarehouse1 -> this.dataWarehouseSchedulerAdapter.create(tenant, dataWarehouse, s, firewallRules)
                                                                                                                .flatMap(p -> this.quotaManagerInputPort.incrementOrDecrementValueForQuota(tenant, Quotas.DATAWAREHOUSES_MAX, 1).thenReturn(p))
                                                                                                                .flatMap(p -> this.searchOperationAdapter.save(tenant, p).thenReturn(p))
                                                                                                        );
                                                                                            });
                                                                                } else if (EXTERNAL.equals(dataWarehouse.getType())) {
                                                                                    // Create secret for admin password
                                                                                    Secret adminPassword = new Secret();
                                                                                    adminPassword.setDescription("Admin password for external datawarehouse " + dataWarehouse.getName());
                                                                                    adminPassword.setName("Admin password for external datawarehouse " + dataWarehouse.getName());
                                                                                    adminPassword.setLabels(Map.of("datawarehouse", dataWarehouse.getId()));
                                                                                    String rawAdminPassword = dataWarehouse.getPassword();
                                                                                    String b64AdminPassword = Base64.getEncoder().encodeToString(rawAdminPassword.getBytes(StandardCharsets.UTF_8));
                                                                                    adminPassword.setData(b64AdminPassword);
                                                                                    return companionSecret(tenant, adminPassword)
                                                                                            .flatMap(s -> {
                                                                                                dataWarehouse.setPassword(s.getId());
                                                                                                return this.dataWarehouseRepositoryAdapter.createDataWarehouse(tenant, dataWarehouse)
                                                                                                        .onErrorStop()
                                                                                                        .flatMap(p -> this.searchOperationAdapter.save(tenant, p)
                                                                                                                .then(this.quotaManagerInputPort.incrementOrDecrementValueForQuota(tenant, Quotas.DATAWAREHOUSES_MAX, 1).thenReturn(p)));
                                                                                            });
                                                                                } else {
                                                                                    return Mono.error(StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException("unsupported type " + dataWarehouse.getType()));
                                                                                }
                                                                            }
                                                                            return Mono.error(StandardErrorCodes.QUOTA_EXCEEDED.wrapAsException("dataWarehouses", b.getT2(), b.getT3(), b.getT4()));
                                                                        })))
                                        .flatMap(p -> {
                                            // Assign to a real user, or assign from a client app and use owner
                                            InternalAuthentication authentication = (InternalAuthentication) a;
                                            if (AuthenticationType.USER.equals(authentication.getType())) {
                                                log.debug("Assign for current user {}/{}", authentication.getUser().getId(), authentication.getUser().getFirstname() + " " + authentication.getUser().getLastname());
                                                return this.rbacService.assignForCurrentUser(tenant, CommonRoles.DATAWAREHOUSE_OWNER, CommonActions.DATAWAREHOUSE, p.getId()).thenReturn(p);
                                            }
                                            log.debug("Assign for owner {}", dataWarehouse.getOwner());
                                            return this.rbacService.assign(
                                                    tenant,
                                                    CommonRoles.DATAWAREHOUSE_OWNER,
                                                    authentication.getType().toString().toLowerCase(Locale.ROOT),
                                                    dataWarehouse.getOwner(),
                                                    CommonActions.DATAWAREHOUSE,
                                                    p.getId()
                                            ).thenReturn(p);
                                        })
                        );
    }

    /** La fonction que nomme le 501 d'un entrepôt géré quand le déploiement n'est pas câblé. */
    public static final String MANAGED_DATABASE_FEATURE = "datawarehouse.managed-database";

    private static final java.security.SecureRandom RANDOM = new java.security.SecureRandom();
    private static final char[] PASSWORD_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789".toCharArray();
    static final int MANAGED_PASSWORD_LENGTH = 40;

    /** Le déploiement des bases gérées (ADR 0100) ; absent des tests qui construisent ce gestionnaire à la main. */
    private ManagedDatabaseSchedulerAdapter managedDatabaseSchedulerAdapter;

    @Autowired(required = false)
    void setManagedDatabaseSchedulerAdapter(ManagedDatabaseSchedulerAdapter managedDatabaseSchedulerAdapter) {
        this.managedDatabaseSchedulerAdapter = managedDatabaseSchedulerAdapter;
    }

    /** Un entrepôt {@code postgresql}, {@code mysql} ou {@code mariadb} GÉRÉ (ADR 0100). */
    static boolean isManagedDatabase(DataWarehouse dataWarehouse) {
        return MANAGED.equals(dataWarehouse.getType())
                && (dataWarehouse.getOptions() instanceof PostgreSQLOptions
                || dataWarehouse.getOptions() instanceof MySQLOptions
                || dataWarehouse.getOptions() instanceof MariaDBOptions);
    }

    /** La fonction que nomme le 501 de l'adoption d'un cluster Zalando (ADR 0119) quand elle est coupée par configuration. */
    public static final String ADOPTED_CLUSTER_FEATURE = "datawarehouse.adopted-cluster";

    /** ADR 0119 : adopter un cluster Zalando existant et le promouvoir (faux par défaut ; faux = 501 {@value #ADOPTED_CLUSTER_FEATURE}). */
    @Setter
    @Value("${graal.datawarehouse.managed.adopted-cluster.enabled:false}")
    private boolean adoptedClusterEnabled;

    private static final tools.jackson.databind.json.JsonMapper CREDENTIALS_JSON = tools.jackson.databind.json.JsonMapper.builder().build();

    /** Un entrepôt GÉRÉ dont le moteur est un cluster Zalando adopté en standby (ADR 0119). */
    static boolean isAdoptedCluster(DataWarehouse dataWarehouse) {
        return MANAGED.equals(dataWarehouse.getType())
                && dataWarehouse.getOptions() instanceof PostgreSQLOptions postgres && postgres.isAdopted();
    }

    /**
     * Le JSON du secret du locataire (clés {@code s3_access_key}, {@code s3_secret_key}, {@code postgres_password},
     * {@code standby_password}, {@code read_only_user}, {@code read_only_password}), ouvert SOUS L'IDENTITÉ DE L'APPELANT : qui
     * n'a pas le droit de lire ce secret ne l'engage pas dans un cluster. Absent : 400.
     */
    private Mono<Map<String, String>> adoptCredentials(Tenant tenant, DataWarehouse dataWarehouse) {
        AdoptOptions adopt = ((PostgreSQLOptions) dataWarehouse.getOptions()).getAdopt();
        if (adopt == null || StringUtils.isBlank(adopt.getCredentialsSecretId())) {
            return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("options.adopt.credentials_secret_id"));
        }
        return this.secretManagerInputPort.findSecretById(tenant, adopt.getCredentialsSecretId())
                .switchIfEmpty(Mono.error(StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException("adopt.credentials_secret_id: secret not found")))
                .flatMap(secret -> {
                    Map<String, String> credentials;
                    try {
                        String json = new String(Base64.getDecoder().decode(secret.getData()), StandardCharsets.UTF_8);
                        credentials = CREDENTIALS_JSON.readValue(json, new tools.jackson.core.type.TypeReference<Map<String, String>>() { });
                    } catch (RuntimeException e) {
                        // Jamais le contenu dans le message.
                        return Mono.error(StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException("adopt.credentials_secret_id: the secret is not a JSON object of strings"));
                    }
                    for (String key : List.of("read_only_user", "read_only_password")) {
                        if (credentials == null || StringUtils.isBlank(credentials.get(key))) {
                            return Mono.error(StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException("adopt.credentials_secret_id: missing key " + key));
                        }
                    }
                    // Le compte lu par graal est LECTURE SEULE : jamais un superutilisateur ni le compte de réplication (revue sécurité).
                    String readOnly = credentials.get("read_only_user").trim().toLowerCase(java.util.Locale.ROOT);
                    if (READ_ONLY_USER_FORBIDDEN.contains(readOnly)) {
                        return Mono.error(StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException(
                                "adopt.credentials_secret_id: read_only_user must be a read-only role, not " + readOnly));
                    }
                    return Mono.just(credentials);
                });
    }

    private static final java.util.Set<String> READ_ONLY_USER_FORBIDDEN = java.util.Set.of("postgres", "standby", "admin", "root", "pgbouncer");

    /**
     * ADR 0119 : un cluster Zalando adopté. Mêmes garanties que {@link #createManagedDatabase} (tout refus AVANT le coffre et la
     * ligne ; le cluster refuse = ni ligne ni secret), sans compte de migration ni TLS généré (Spilo a le sien, {@code require}).
     * La ligne est notée standby ; le secret scellé est le mot de passe du compte en LECTURE SEULE de la source, seul utilisé en JDBC.
     */
    private Mono<DataWarehouse> createAdoptedDatabase(Tenant tenant, DataWarehouse dataWarehouse) {
        PostgreSQLOptions options = (PostgreSQLOptions) dataWarehouse.getOptions();
        return adoptCredentials(tenant, dataWarehouse).flatMap(credentials -> {
            options.setStandby(true);
            options.setSslMode("require");
            dataWarehouse.setUsername(credentials.get("read_only_user"));
            Secret secret = new Secret();
            secret.setDescription("Read-only password for adopted datawarehouse " + dataWarehouse.getName());
            secret.setName("Read-only password for adopted datawarehouse " + dataWarehouse.getName());
            secret.setLabels(companionLabels(dataWarehouse));
            secret.setData(Base64.getEncoder().encodeToString(credentials.get("read_only_password").getBytes(StandardCharsets.UTF_8)));
            return this.managedDatabaseSchedulerAdapter.prepare(tenant, dataWarehouse)
                    .then(Mono.defer(() -> admit(tenant, dataWarehouse)))
                    .then(Mono.defer(() -> companionSecret(tenant, secret)))
                    .flatMap(sealed -> {
                        dataWarehouse.setPassword(sealed.getId());
                        return this.dataWarehouseRepositoryAdapter.createDataWarehouse(tenant, dataWarehouse)
                                .onErrorStop()
                                .flatMap(created -> this.managedDatabaseSchedulerAdapter.adopt(tenant, dataWarehouse, credentials)
                                        .onErrorResume(e -> this.dataWarehouseRepositoryAdapter.deleteDataWarehouse(tenant, dataWarehouse)
                                                .onErrorResume(cleanup -> {
                                                    log.error("Entrepôt {} : ligne non retirée après l'échec de l'adoption", dataWarehouse.getId(), cleanup);
                                                    return Mono.empty();
                                                })
                                                .then(Mono.defer(() -> dropSealed(tenant, dataWarehouse, sealed.getId(), null)))
                                                .then(Mono.<DataWarehouse>error(e))))
                                .flatMap(deployed -> this.dataWarehouseRepositoryAdapter.updateDataWarehouse(tenant, dataWarehouse)
                                        .flatMap(p -> this.quotaManagerInputPort.incrementOrDecrementValueForQuota(tenant, Quotas.DATAWAREHOUSES_MAX, 1).thenReturn(p))
                                        .flatMap(p -> this.searchOperationAdapter.save(tenant, p).thenReturn(p))
                                        .onErrorResume(e -> undoDeployedDatabase(tenant, dataWarehouse, sealed.getId(), null).then(Mono.<DataWarehouse>error(e))));
                    });
        });
    }

    /**
     * ADR 0119, {@code POST /datawarehouses/{id}/promote} : le standby devient inscriptible (IRRÉVERSIBLE : plus de retour au
     * rejeu). Ordre : fonction coupée (501), droit {@code /datawarehouse/edit} (403), entrepôt (404), 400 si ce n'est pas un
     * cluster adopté, 409 {@code DATAWAREHOUSE_NOT_STANDBY} s'il ne l'est plus. Le cluster d'abord, la ligne ensuite : si la
     * ligne échoue, un second appel (409 ou rejeu) est sans danger, le CR étant déjà sans {@code standby}.
     */
    @Override
    public Mono<DataWarehouse> promoteDataWarehouse(Tenant tenant, String id) {
        if (!this.adoptedClusterEnabled || this.managedDatabaseSchedulerAdapter == null) {
            return Mono.error(new FeatureDisabledException(ADOPTED_CLUSTER_FEATURE));
        }
        return this.rbacService.doIfPermission(tenant, CommonActions.DATAWAREHOUSE, id, CommonActions.DATAWAREHOUSE_EDIT,
                this.dataWarehouseRepositoryAdapter.findDataWarehouseById(tenant, id)
                        .flatMap(dataWarehouse -> {
                            if (!isAdoptedCluster(dataWarehouse)) {
                                return Mono.<DataWarehouse>error(StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException(
                                        "only an adopted cluster can be promoted"));
                            }
                            PostgreSQLOptions options = (PostgreSQLOptions) dataWarehouse.getOptions();
                            if (!Boolean.TRUE.equals(options.getStandby())) {
                                return Mono.<DataWarehouse>error(StandardErrorCodes.DATAWAREHOUSE_NOT_STANDBY.conflict(id));
                            }
                            return this.managedDatabaseSchedulerAdapter.promote(tenant, dataWarehouse)
                                    .then(Mono.defer(() -> {
                                        options.setStandby(false);
                                        return inTransaction(this.dataWarehouseRepositoryAdapter.updateDataWarehouse(tenant, dataWarehouse));
                                    }))
                                    .thenReturn(dataWarehouse);
                        }));
    }

    /** La fonction que nomme le 501 de la montée de majeure quand l'adaptateur des bases gérées manque. */
    public static final String MANAGED_UPGRADE_FEATURE = "datawarehouse.managed-upgrade";

    /** Intervalle de suivi d'une montée de majeure d'une base gérée (graal.datawarehouse.managed.upgrade.poll-seconds). */
    @Setter
    @Value("${graal.datawarehouse.managed.upgrade.poll-seconds:10}")
    private long upgradePollSeconds = 10;

    /** Durée maximale d'un suivi (heures) ; passée, la montée continue sur le cluster et un nouvel appel reprend le suivi. */
    @Setter
    @Value("${graal.datawarehouse.managed.upgrade.follow-hours:14}")
    private long upgradeFollowHours = 14;

    /** Les montées que CETTE instance suit (un seul suivi par entrepôt ; un redémarrage se rattrape par un nouvel appel). */
    private final java.util.Set<String> upgradesFollowed = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * ADR 0100 (addendum « montée de majeure ») et ADR 0119, {@code POST /datawarehouses/{id}/upgrade} : monte la majeure
     * PostgreSQL de l'entrepôt vers celle que la plateforme déploie (image {@code managed.images.postgresql}, ou
     * {@code zalando.default-version} d'un cluster adopté). Ordre : droit {@code /datawarehouse/edit} (403), entrepôt (404), 400
     * si ce n'est pas une PostgreSQL gérée, 409 {@code DATAWAREHOUSE_UPGRADE_REFUSED} nommé (encore en standby, sans archive de
     * sauvegarde, arrêté, déjà à la cible, montée déjà en cours). Une base gérée est ARRÊTÉE puis copiée dans un nouveau
     * répertoire de son volume ; une base adoptée est montée par l'opérateur. Rend dès que la montée est lancée : l'état se lit
     * par {@code GET} ({@code starting} pendant la copie, {@code failed} si elle a échoué), et cette instance suit la copie
     * jusqu'à la bascule.
     */
    @Override
    public Mono<DataWarehouse> upgradeDataWarehouse(Tenant tenant, String id) {
        if (this.managedDatabaseSchedulerAdapter == null) {
            return Mono.error(new FeatureDisabledException(MANAGED_UPGRADE_FEATURE));
        }
        return this.rbacService.doIfPermission(tenant, CommonActions.DATAWAREHOUSE, id, CommonActions.DATAWAREHOUSE_EDIT,
                this.dataWarehouseRepositoryAdapter.findDataWarehouseById(tenant, id)
                        .flatMap(dataWarehouse -> {
                            if (!MANAGED.equals(dataWarehouse.getType()) || !(dataWarehouse.getOptions() instanceof PostgreSQLOptions options)) {
                                return Mono.<DataWarehouse>error(StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException(
                                        "only a managed PostgreSQL can be upgraded"));
                            }
                            if (options.isAdopted()) {
                                if (!this.adoptedClusterEnabled) {
                                    return Mono.<DataWarehouse>error(new FeatureDisabledException(ADOPTED_CLUSTER_FEATURE));
                                }
                                if (Boolean.TRUE.equals(options.getStandby())) {
                                    return Mono.<DataWarehouse>error(StandardErrorCodes.DATAWAREHOUSE_UPGRADE_REFUSED.conflict(id,
                                            "the cluster is still a standby of its source: its major is the source's, promote it first"));
                                }
                                if (options.getAdopt() == null || options.getAdopt().getBackupSecret() == null || options.getAdopt().getBackupSecret().isBlank()) {
                                    return Mono.<DataWarehouse>error(StandardErrorCodes.DATAWAREHOUSE_UPGRADE_REFUSED.conflict(id,
                                            "the cluster has no archive of its own (adopt.backup_secret): set it, and check a base backup exists, first"));
                                }
                            }
                            return this.managedDatabaseSchedulerAdapter.upgrade(tenant, dataWarehouse, false)
                                    .flatMap(phase -> afterUpgradeStep(tenant, dataWarehouse, phase))
                                    .thenReturn(dataWarehouse);
                        }));
    }

    private Mono<Void> afterUpgradeStep(Tenant tenant, DataWarehouse dataWarehouse, String phase) {
        log.info("Entrepôt {} : montée de majeure, phase {}", dataWarehouse.getId(), phase);
        return switch (phase) {
            case "switched", "upgrading" -> inTransaction(this.dataWarehouseRepositoryAdapter.updateDataWarehouse(tenant, dataWarehouse)).then();
            case "failed" -> Mono.empty();
            // Le suivi tourne hors de la requête : il reprend le contexte Reactor de l'appelant (identité, droits), faute de quoi
            // chacune de ses lectures (l'infrastructure de l'entrepôt) rendait « introuvable » et la copie n'était jamais basculée.
            default -> Mono.deferContextual(ctx -> {
                followUpgrade(tenant, dataWarehouse, ctx);
                return Mono.<Void>empty();
            });
        };
    }

    /** Suit une copie jusqu'à la bascule (ou l'échec) : un pas toutes les {@code poll-seconds}, la ligne mise à jour à la fin. */
    private void followUpgrade(Tenant tenant, DataWarehouse dataWarehouse, reactor.util.context.ContextView context) {
        if (!this.upgradesFollowed.add(dataWarehouse.getId())) {
            return;
        }
        long polls = Math.max(1, this.upgradeFollowHours * 3600 / Math.max(1, this.upgradePollSeconds));
        Mono.defer(() -> this.managedDatabaseSchedulerAdapter.upgrade(tenant, dataWarehouse, true))
                .flatMap(phase -> "switched".equals(phase) || "failed".equals(phase)
                        ? Mono.just(phase) : Mono.<String>error(new UpgradePending()))
                .retryWhen(reactor.util.retry.Retry.fixedDelay(polls, Duration.ofSeconds(Math.max(1, this.upgradePollSeconds)))
                        .filter(UpgradePending.class::isInstance))
                .flatMap(phase -> afterUpgradeStep(tenant, dataWarehouse, phase).thenReturn(phase))
                .doFinally(signal -> this.upgradesFollowed.remove(dataWarehouse.getId()))
                .contextWrite(context)
                .subscribe(phase -> log.info("Entrepôt {} : suivi de la montée terminé ({})", dataWarehouse.getId(), phase),
                        e -> log.warn("Entrepôt {} : suivi de la montée interrompu ({}); un nouvel appel de upgrade le reprend",
                                dataWarehouse.getId(), e.toString()));
    }

    /** Signal interne du suivi : la montée n'est pas finie. */
    private static final class UpgradePending extends RuntimeException {
        UpgradePending() {
            super("upgrade pending", null, false, false);
        }
    }

    /** Un mot de passe alphanumérique tiré de {@link java.security.SecureRandom} (pas de caractère à échapper dans un URL JDBC). */
    static String generatePassword() {
        char[] password = new char[MANAGED_PASSWORD_LENGTH];
        for (int i = 0; i < password.length; i++) {
            password[i] = PASSWORD_ALPHABET[RANDOM.nextInt(PASSWORD_ALPHABET.length)];
        }
        return new String(password);
    }

    /**
     * Une base gérée : tout ce qui peut la refuser (infrastructure, type d'instance, stockage) AVANT le coffre, la ligne
     * et le cluster ; puis le mot de passe, scellé dans le coffre du locataire ; la ligne ; le déploiement. Si le cluster
     * refuse, la ligne et le secret scellé ne restent pas.
     */
    private Mono<DataWarehouse> createManagedDatabase(Tenant tenant, DataWarehouse dataWarehouse) {
        // Two accounts. The SUPERUSER password goes to the Secret of the tenant's namespace only (deployment and admin);
        // the sealed vault secret, the one the warehouse's JDBC opens, is the READ-ONLY, non-superuser account's.
        // A third one (ADR 0100, addendum of 2026-11-12): the MIGRATION account (graal_migrate, writes, never a superuser),
        // sealed as a HELD secret — only a database-migration run whose identity has /datawarehouse/edit receives it.
        String adminPassword = generatePassword();
        String rawPassword = generatePassword();
        String migrationPassword = generatePassword();
        Secret secret = new Secret();
        secret.setDescription("Read-only password for managed datawarehouse " + dataWarehouse.getName());
        secret.setName("Read-only password for managed datawarehouse " + dataWarehouse.getName());
        secret.setLabels(companionLabels(dataWarehouse));
        secret.setData(Base64.getEncoder().encodeToString(rawPassword.getBytes(StandardCharsets.UTF_8)));
        return this.managedDatabaseSchedulerAdapter.prepare(tenant, dataWarehouse)
                // ADR 0100 §4 : ses pods comptent dans runs.cpu.max / runs.memory.max, refusé AVANT le coffre et le cluster.
                .then(Mono.defer(() -> admit(tenant, dataWarehouse)))
                .then(Mono.defer(() -> companionSecret(tenant, secret)))
                .flatMap(sealed -> Mono.defer(() -> migrationSecret(tenant, dataWarehouse, migrationPassword))
                        .onErrorResume(e -> dropSealed(tenant, dataWarehouse, sealed.getId(), null).then(Mono.<Secret>error(e)))
                        .flatMap(migration -> {
                    String migrationId = migration.getId();
                    dataWarehouse.setPassword(sealed.getId());
                    return this.dataWarehouseRepositoryAdapter.createDataWarehouse(tenant, dataWarehouse)
                            .onErrorStop()
                            .flatMap(created -> this.managedDatabaseSchedulerAdapter.create(tenant, dataWarehouse, adminPassword, rawPassword, migrationPassword)
                                    // Le cluster a refusé : ni la ligne ni les secrets scellés ne restent, sans objet derrière eux.
                                    .onErrorResume(e -> this.dataWarehouseRepositoryAdapter.deleteDataWarehouse(tenant, dataWarehouse)
                                            .onErrorResume(cleanup -> {
                                                log.error("Entrepôt {} : ligne non retirée après l'échec du déploiement", dataWarehouse.getId(), cleanup);
                                                return Mono.empty();
                                            })
                                            .then(Mono.defer(() -> dropSealed(tenant, dataWarehouse, sealed.getId(), migrationId)))
                                            .then(Mono.<DataWarehouse>error(e))))
                            // Le certificat (public) que le déploiement vient de générer : gardé dans la ligne, épinglé
                            // par graal-api et rendu par GET (ADR 0100, suite du lot 1). Même transaction que la ligne.
                            .flatMap(deployed -> this.dataWarehouseRepositoryAdapter.updateDataWarehouse(tenant, dataWarehouse)
                                    .flatMap(p -> this.dataWarehouseRepositoryAdapter.setMigrationSecretIdIfAbsent(tenant, dataWarehouse.getId(), migrationId).thenReturn(p))
                                    .flatMap(p -> this.quotaManagerInputPort.incrementOrDecrementValueForQuota(tenant, Quotas.DATAWAREHOUSES_MAX, 1).thenReturn(p))
                                    .flatMap(p -> this.searchOperationAdapter.save(tenant, p).thenReturn(p))
                                    // Revue de #466 : une étape APRÈS le déploiement échoue — la transaction annule la
                                    // ligne, mais StatefulSet, volume et Secrets du namespace client resteraient sans
                                    // ligne pour les retrouver. Ils partent (purge : rien n'a encore de données), puis
                                    // les secrets scellés, comme quand le cluster refuse.
                                    .onErrorResume(e -> undoDeployedDatabase(tenant, dataWarehouse, sealed.getId(), migrationId).then(Mono.<DataWarehouse>error(e))));
                }));
    }

    /**
     * Le mot de passe du compte de migration, scellé comme SECRET TENU ({@link HeldSecrets#DATAWAREHOUSE_MIGRATION_LABEL}) :
     * ni {@code /secret/read} ni {@code /secret/delete} ne l'ouvrent ni ne le retirent, seul ce gestionnaire le fait.
     */
    private Mono<Secret> migrationSecret(Tenant tenant, DataWarehouse dataWarehouse, String migrationPassword) {
        Secret secret = new Secret();
        secret.setDescription("Migration account password for managed datawarehouse " + dataWarehouse.getName());
        secret.setName("Migration account password for managed datawarehouse " + dataWarehouse.getName());
        Map<String, String> labels = new HashMap<>();
        labels.put(HeldSecrets.DATAWAREHOUSE_MIGRATION_LABEL, dataWarehouse.getId());
        secret.setLabels(labels);
        secret.setData(Base64.getEncoder().encodeToString(migrationPassword.getBytes(StandardCharsets.UTF_8)));
        return companionSecret(tenant, secret);
    }

    /** Retire les secrets scellés d'une création qui échoue (celui du compte en lecture seule, celui de la migration) ; journalise. */
    private Mono<Void> dropSealed(Tenant tenant, DataWarehouse dataWarehouse, String sealedId, String migrationId) {
        Mono<Void> readOnly = sealedId == null ? Mono.empty() : SystemAuthentications.runAsSystem(
                        this.secretManagerInputPort.deleteSecretById(tenant, sealedId), tenant.getId(), this.issuerOrigin)
                .onErrorResume(cleanup -> {
                    log.error("Entrepôt {} : secret scellé non retiré après l'échec de la création", dataWarehouse.getId(), cleanup);
                    return Mono.empty();
                })
                .then();
        return readOnly.then(Mono.defer(() -> dropMigrationSecret(tenant, dataWarehouse, migrationId)));
    }

    /**
     * L'identifiant du secret tenu du compte de migration d'une base GÉRÉE, lu AVANT la suppression de la ligne ; vide pour
     * tout autre entrepôt ou si la colonne est illisible (journalisé : la suppression continue).
     */
    private Mono<Optional<String>> migrationSecretIdOf(Tenant tenant, DataWarehouse dataWarehouse) {
        if (!isManagedDatabase(dataWarehouse)) {
            return Mono.just(Optional.empty());
        }
        return Mono.defer(() -> this.dataWarehouseRepositoryAdapter.findMigrationSecretId(tenant, dataWarehouse.getId()))
                .map(Optional::of)
                .defaultIfEmpty(Optional.empty())
                .onErrorResume(e -> {
                    log.error("Entrepôt {} : identifiant du secret de migration illisible", dataWarehouse.getId(), e);
                    return Mono.just(Optional.empty());
                });
    }

    /** Le secret tenu du compte de migration ; un coffre qui refuse ne fait pas échouer l'appelant (journalisé). */
    private Mono<Void> dropMigrationSecret(Tenant tenant, DataWarehouse dataWarehouse, String migrationId) {
        if (StringUtils.isBlank(migrationId)) {
            return Mono.empty();
        }
        return Mono.defer(() -> this.secretManagerInputPort.internalDeleteHeldSecret(tenant, migrationId))
                .onErrorResume(cleanup -> {
                    log.error("Entrepôt {} : secret tenu {} du compte de migration non retiré", dataWarehouse.getId(), migrationId, cleanup);
                    return Mono.empty();
                })
                .then();
    }

    /** Ce qu'une création de base gérée a posé après le déploiement : les objets du cluster, la ligne, les secrets scellés. */
    private Mono<Void> undoDeployedDatabase(Tenant tenant, DataWarehouse dataWarehouse, String sealedId, String migrationId) {
        return this.managedDatabaseSchedulerAdapter.delete(tenant, dataWarehouse, true)
                .onErrorResume(cleanup -> {
                    log.error("Entrepôt {} : objets du cluster non retirés après l'échec de la création", dataWarehouse.getId(), cleanup);
                    return Mono.empty();
                })
                .then(Mono.defer(() -> this.dataWarehouseRepositoryAdapter.deleteDataWarehouse(tenant, dataWarehouse)))
                .onErrorResume(cleanup -> {
                    log.error("Entrepôt {} : ligne non retirée après l'échec de la création", dataWarehouse.getId(), cleanup);
                    return Mono.empty();
                })
                .then(Mono.defer(() -> dropSealed(tenant, dataWarehouse, sealedId, migrationId)))
                .then();
    }

    /**
     * Le compte de MIGRATION d'une base gérée créée avant lui (ADR 0100, addendum du 2026-11-12), posé à la reprise
     * suivante comme le TLS : Secret {@code <svc>-migrate} et conteneur {@code accounts} (le pod redémarre une fois), puis
     * le mot de passe — celui du Secret, qui gagne contre deux reprises concurrentes — scellé comme secret tenu, et son
     * identifiant écrit dans la ligne SEULEMENT s'il n'y en a pas (une transaction courte) ; le perdant retire le sien.
     * Une base qui l'a déjà : rien (le conteneur réaligne le compte à chaque démarrage du pod).
     */
    private Mono<Void> ensureMigrationAccount(Tenant tenant, DataWarehouse dataWarehouse) {
        if (isAdoptedCluster(dataWarehouse)) {
            // ADR 0119 : un cluster adopté n'a pas de compte de migration posé par graal.
            return Mono.empty();
        }
        return this.dataWarehouseRepositoryAdapter.findMigrationSecretId(tenant, dataWarehouse.getId())
                .filter(StringUtils::isNotBlank)
                // A column whose held secret is gone (a failure between two writes): emptied, then provisioned again.
                .flatMap(existing -> this.secretManagerInputPort.internalOpenHeldSecret(tenant, existing)
                        .map(secret -> true)
                        .switchIfEmpty(Mono.defer(() -> {
                            log.warn("Entrepôt {} : la colonne cite le secret de migration {}, absent du coffre — compte reposé",
                                    dataWarehouse.getId(), existing);
                            return inTransaction(this.dataWarehouseRepositoryAdapter.clearMigrationSecretId(tenant, dataWarehouse.getId(), existing))
                                    .thenReturn(false);
                        })))
                .defaultIfEmpty(false)
                .flatMap(provisioned -> provisioned
                        ? Mono.<Void>empty()
                        : this.managedDatabaseSchedulerAdapter.enableMigrationAccount(tenant, dataWarehouse, generatePassword())
                        .flatMap(password -> migrationSecret(tenant, dataWarehouse, password))
                        .flatMap(sealed -> inTransaction(this.dataWarehouseRepositoryAdapter.setMigrationSecretIdIfAbsent(tenant, dataWarehouse.getId(), sealed.getId()))
                                // The column could not be written: no route could ever remove this held secret — drop it now.
                                .onErrorResume(e -> dropMigrationSecret(tenant, dataWarehouse, sealed.getId()).then(Mono.<Boolean>error(e)))
                                .flatMap(won -> won ? Mono.<Void>empty() : dropMigrationSecret(tenant, dataWarehouse, sealed.getId()))));
    }

    /**
     * {@inheritDoc}
     *
     * <p>Ordre : base gérée (sinon 400), identité du job présente (400 {@code MISSING_PARAMETER}), {@code /datawarehouse/edit}
     * de cette IDENTITÉ sur l'entrepôt (400 {@code DATAWAREHOUSE_INVALID} nommé : jamais le droit du lanceur), compte posé
     * (400 nommé : {@code POST …/start} le pose), puis le secret tenu ouvert. Rien n'est rendu par l'API.</p>
     */
    @Override
    public Mono<String> internalMigrationPassword(Tenant tenant, DataWarehouse dataWarehouse, String identityId) {
        if (!isManagedDatabase(dataWarehouse)) {
            return Mono.error(StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException(
                    "only a managed postgresql, mysql or mariadb data warehouse has a migration account"));
        }
        if (StringUtils.isBlank(identityId)) {
            return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("identity_id"));
        }
        String id = dataWarehouse.getId();
        return this.rbacService.hasPermission(tenant,
                        graal.systems.security.rbac.Scope.of(CommonActions.DATAWAREHOUSE, id, CommonActions.DATAWAREHOUSE_EDIT), "client", identityId)
                .defaultIfEmpty(false)
                .flatMap(granted -> granted ? Mono.<Void>empty() : Mono.error(StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException(
                        "the identity " + identityId + " of the job may not write into managed data warehouse " + id
                                + ": a database-migration run receives the migration account only if its identity has "
                                + CommonActions.DATAWAREHOUSE_EDIT + " on " + CommonActions.DATAWAREHOUSE + " " + id)))
                .then(Mono.defer(() -> this.dataWarehouseRepositoryAdapter.findMigrationSecretId(tenant, id)))
                .filter(StringUtils::isNotBlank)
                .flatMap(secretId -> this.secretManagerInputPort.internalOpenHeldSecret(tenant, secretId))
                .filter(secret -> StringUtils.isNotBlank(secret.getData()))
                .map(secret -> new String(Base64.getDecoder().decode(secret.getData()), StandardCharsets.UTF_8))
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException(
                        "managed data warehouse " + id + " has no migration account yet (created before it):"
                                + " POST /datawarehouses/" + id + "/start provisions it (its pod restarts once)")));
    }

    /**
     * Un moteur SQL dédié (ADR 0100, lot 2) : tout ce qui peut le refuser AVANT le coffre et le cluster ; puis le mot
     * de passe du compte en LECTURE SEULE (le seul compte du moteur), scellé dans le coffre du locataire — seul son
     * condensé bcrypt part au namespace ; le déploiement, qui pose le certificat (public) dans les options ; enfin la
     * ligne. Le cluster refuse : le secret scellé part. La ligne échoue : les objets du cluster et le secret partent.
     */
    private Mono<DataWarehouse> createDedicatedSqlEngine(Tenant tenant, DataWarehouse dataWarehouse) {
        String rawPassword = generatePassword();
        Secret secret = new Secret();
        secret.setDescription("Read-only password for dedicated SQL engine " + dataWarehouse.getName());
        secret.setName("Read-only password for dedicated SQL engine " + dataWarehouse.getName());
        secret.setLabels(Map.of("datawarehouse", dataWarehouse.getId()));
        secret.setData(Base64.getEncoder().encodeToString(rawPassword.getBytes(StandardCharsets.UTF_8)));
        return this.managedSqlEngineSchedulerAdapter.prepare(tenant, dataWarehouse)
                // ADR 0100 §4 : coordinateur et workers comptent dans runs.cpu.max / runs.memory.max.
                .then(Mono.defer(() -> admit(tenant, dataWarehouse)))
                .then(Mono.defer(() -> companionSecret(tenant, secret)))
                .flatMap(sealed -> {
                    dataWarehouse.setPassword(sealed.getId());
                    return this.managedSqlEngineSchedulerAdapter.create(tenant, dataWarehouse, rawPassword)
                            .flatMap(deployed -> this.dataWarehouseRepositoryAdapter.createDataWarehouse(tenant, dataWarehouse)
                                    .onErrorResume(e -> this.managedSqlEngineSchedulerAdapter.delete(tenant, dataWarehouse)
                                            .onErrorResume(cleanup -> {
                                                log.error("Entrepôt {} : objets du cluster non retirés après l'échec de la ligne", dataWarehouse.getId(), cleanup);
                                                return Mono.empty();
                                            })
                                            .then(Mono.<DataWarehouse>error(e))))
                            .onErrorResume(e -> Mono.defer(() -> SystemAuthentications.runAsSystem(
                                            this.secretManagerInputPort.deleteSecretById(tenant, sealed.getId()), tenant.getId(), this.issuerOrigin))
                                    .onErrorResume(cleanup -> {
                                        log.error("Entrepôt {} : secret scellé non retiré après l'échec du déploiement", dataWarehouse.getId(), cleanup);
                                        return Mono.empty();
                                    })
                                    .then(Mono.<DataWarehouse>error(e)));
                })
                .flatMap(p -> this.quotaManagerInputPort.incrementOrDecrementValueForQuota(tenant, Quotas.DATAWAREHOUSES_MAX, 1).thenReturn(p))
                .flatMap(p -> this.searchOperationAdapter.save(tenant, p).thenReturn(p));
    }

    /** Les quotas de ressources d'un entrepôt géré (ADR 0100 §4) ; absent des tests qui construisent ce gestionnaire à la main. */
    private DataWarehouseQuotaGuard dataWarehouseQuotaGuard;

    @Autowired(required = false)
    void setDataWarehouseQuotaGuard(DataWarehouseQuotaGuard dataWarehouseQuotaGuard) {
        this.dataWarehouseQuotaGuard = dataWarehouseQuotaGuard;
    }

    private Mono<Void> admit(Tenant tenant, DataWarehouse dataWarehouse) {
        return this.dataWarehouseQuotaGuard == null ? Mono.empty() : this.dataWarehouseQuotaGuard.admit(tenant, dataWarehouse);
    }

    /**
     * Reprise (ADR 0100 §4) : un entrepôt noté ARRÊTÉ repasse les quotas, puis est noté en marche AVANT le démarrage
     * (un échec le laisse compté plutôt qu'oublié, comme un espace) ; un entrepôt déjà en marche n'est ni recompté ni
     * refusé — démarrer est idempotent.
     */
    private Mono<Void> admitIfStopped(Tenant tenant, DataWarehouse dataWarehouse) {
        // Sa PROPRE transaction, courte (revue de #466) : le verrou des quotas du locataire est tenu jusqu'au commit de
        // `stopped = false`, pas pendant les appels au cluster qui suivent.
        return inTransaction(this.dataWarehouseRepositoryAdapter.isDataWarehouseStopped(tenant, dataWarehouse.getId())
                .defaultIfEmpty(false)
                .flatMap(stopped -> stopped
                        ? admit(tenant, dataWarehouse).then(Mono.defer(() ->
                        this.dataWarehouseRepositoryAdapter.markDataWarehouseStopped(tenant, dataWarehouse.getId(), false)))
                        : Mono.<Void>empty()));
    }

    /**
     * TLS d'une base gérée créée avant lui (lot 1) : posé à la reprise suivante ({@code POST …/start}), qui relance son
     * pod ; le certificat est gardé dans la ligne (graal-api l'épingle aussitôt). Une base qui l'a déjà : rien.
     * Revue de #466 : les appels au cluster (Secret, StatefulSet) se font HORS de toute transaction R2DBC, puis la ligne
     * s'écrit dans une transaction courte ; deux reprises concurrentes reçoivent le MÊME certificat (celui du Secret,
     * jamais remplacé tant qu'il est le nôtre : {@code enableTls}), la ligne et le Secret ne divergent pas.
     */
    private Mono<Void> ensureTls(Tenant tenant, DataWarehouse dataWarehouse) {
        if (isAdoptedCluster(dataWarehouse)) {
            // ADR 0119 : Spilo porte son propre TLS (auto-signé), joint en sslmode=require.
            return Mono.empty();
        }
        ExternalDataWarehouseOptions options = (ExternalDataWarehouseOptions) dataWarehouse.getOptions();
        if (StringUtils.isNotBlank(options.getTlsCertificate())) {
            return Mono.empty();
        }
        return this.managedDatabaseSchedulerAdapter.enableTls(tenant, dataWarehouse)
                .flatMap(pem -> {
                    options.setTlsCertificate(pem);
                    dataWarehouse.setUpdated(this.instantFactory.now());
                    return inTransaction(this.dataWarehouseRepositoryAdapter.updateDataWarehouse(tenant, dataWarehouse));
                })
                .then();
    }

    /** Les transactions courtes de la reprise (revue de #466) ; absent des tests qui construisent ce gestionnaire à la main. */
    private org.springframework.transaction.ReactiveTransactionManager transactionManager;

    @Autowired(required = false)
    void setTransactionManager(org.springframework.transaction.ReactiveTransactionManager transactionManager) {
        this.transactionManager = transactionManager;
    }

    private <T> Mono<T> inTransaction(Mono<T> work) {
        return this.transactionManager == null ? work
                : org.springframework.transaction.reactive.TransactionalOperator.create(this.transactionManager).transactional(work);
    }

    /** Le déploiement des moteurs SQL dédiés (ADR 0100, lot 2) ; absent des tests qui construisent ce gestionnaire à la main. */
    private ManagedSqlEngineSchedulerAdapter managedSqlEngineSchedulerAdapter;

    @Autowired(required = false)
    void setManagedSqlEngineSchedulerAdapter(ManagedSqlEngineSchedulerAdapter managedSqlEngineSchedulerAdapter) {
        this.managedSqlEngineSchedulerAdapter = managedSqlEngineSchedulerAdapter;
    }

    /**
     * Le secret du mot de passe d'un entrepôt, créé comme SYSTÈME (ADR 0096) : le droit de créer
     * l'entrepôt suffit, il n'exige pas en plus {@code /secret/create} sur le locataire. Label
     * {@code datawarehouse} ; il s'ouvre ensuite comme système ({@link #engineSecret}).
     */
    /**
     * Labels du secret scellé d'une base gérée : l'entrepôt, et son projet s'il en a un (2026-11-06 :
     * sans le projet, ce secret était le seul d'un locataire à rester invisible depuis le projet).
     */
    static Map<String, String> companionLabels(DataWarehouse dataWarehouse) {
        Map<String, String> labels = new HashMap<>();
        labels.put("datawarehouse", dataWarehouse.getId());
        String project = dataWarehouse.getLabels() == null ? null : dataWarehouse.getLabels().get(LowCodeCredentials.PROJECT_LABEL);
        if (project != null && !project.isBlank()) {
            labels.put(LowCodeCredentials.PROJECT_LABEL, project);
        }
        return labels;
    }

    private Mono<Secret> companionSecret(Tenant tenant, Secret secret) {
        return SystemAuthentications.runAsSystem(this.secretManagerInputPort.createSecret(tenant, secret), tenant.getId(), this.issuerOrigin);
    }

    private Mono<List<FirewallRule>> fetchFirewallRules(Tenant tenant, DataWarehouse dataWarehouse) {
        if (MANAGED.equals(dataWarehouse.getType())) {
            return this.firewallRegistryAdapter.findFirewallRules(tenant.getId()).collectList();
        }
        return Mono.just(List.of());
    }

    @Override
    public Mono<DataWarehouse> updateDataWarehouse(Tenant tenant, DataWarehouse oldDataWarehouse, DataWarehouse newDataWarehouse) {

        // Le refus était CONSTRUIT puis jeté (`Mono.error(...)` en instruction, sans `return`) : un PATCH
        // changeait le type en silence, et des options absentes sortaient en NPE, donc 500 (2026-10-03,
        // NoDiscardedErrorTest).
        if (newDataWarehouse.getOptions() == null) {
            return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("options"));
        }
        if (oldDataWarehouse.getOptions() != null && !oldDataWarehouse.getOptions().getClass().equals(newDataWarehouse.getOptions().getClass())) {
            return Mono.error(StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException("type can not be changed"));
        }
        // `managed` ↔ `external` non plus (revue de sécurité de #439) : un moteur dédié passé `external` garderait l'hôte
        // posé par le serveur, un schéma de la plateforme passé `managed` serait lu comme un moteur déployé.
        if (!Objects.equals(oldDataWarehouse.getType(), newDataWarehouse.getType())) {
            return Mono.error(StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException("type can not be changed"));
        }
        String sqlEngineChanged = sqlEngineChange(oldDataWarehouse, newDataWarehouse);
        if (sqlEngineChanged != null) {
            return Mono.error(StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException(sqlEngineChanged + " of a trino or starburst data warehouse can not be changed"));
        }
        if (!isManagedDatabase(oldDataWarehouse) && oldDataWarehouse.getOptions() instanceof ExternalDataWarehouseOptions before
                && newDataWarehouse.getOptions() instanceof ExternalDataWarehouseOptions after) {
            // Un entrepôt EXTERNE n'a pas de certificat posé par le serveur : un PATCH n'en écrit pas (lecture seule).
            after.setTlsCertificate(before.getTlsCertificate());
        }
        if (oldDataWarehouse.getOptions() instanceof PostgreSQLOptions beforePg
                && newDataWarehouse.getOptions() instanceof PostgreSQLOptions afterPg) {
            // ADR 0119 : `standby` n'est jamais lu d'un corps (seule la promotion le change), et ni le moteur ni l'adoption
            // ne se changent par PATCH (un PATCH ne fait ni adopter ni « dé-adopter » un entrepôt).
            if (!Objects.equals(beforePg.getEngine(), afterPg.getEngine())
                    || !(beforePg.getAdopt() == null ? afterPg.getAdopt() == null : beforePg.getAdopt().sameSourceAs(afterPg.getAdopt()))) {
                return Mono.error(StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException(
                        "engine or adopt (client_namespaces and backup_secret apart) of a data warehouse can not be changed"));
            }
            afterPg.setStandby(beforePg.getStandby());
        }
        // La version est celle que le serveur constate (création, bascule d'une montée) : jamais lue d'un corps de PATCH.
        newDataWarehouse.setVersion(oldDataWarehouse.getVersion());
        if (isManagedDatabase(oldDataWarehouse)) {
            // L'hôte d'une base gérée est celui que la politique JDBC admet : il ne change jamais après la création.
            String changed = managedDatabaseChange(oldDataWarehouse, newDataWarehouse);
            if (changed != null) {
                return Mono.error(StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException(changed + " of a managed data warehouse can not be changed"));
            }
        }
        return this.rbacService.doIfPermission(tenant, CommonActions.DATAWAREHOUSE, oldDataWarehouse.getId(), CommonActions.DATAWAREHOUSE_EDIT,
                DataResourceRights.doIfCanAttach(this.rbacService, tenant, newDataWarehouse.getLabels(), oldDataWarehouse.getLabels(), Mono.just(true))
                        .then(UserLabels.verify(newDataWarehouse.getMetadata(), StandardErrorCodes.DATAWAREHOUSE_INVALID))
                        .then(Mono.defer(() -> updateAdoptedClients(tenant, oldDataWarehouse, newDataWarehouse)))
                        .then(Mono.defer(() -> updateAdoptedBackup(tenant, oldDataWarehouse, newDataWarehouse)))
                        .then(Mono.defer(() -> this.dataWarehouseRepositoryAdapter.updateDataWarehouse(tenant, newDataWarehouse)))
                        .flatMap(j ->
                                update(tenant, newDataWarehouse)
                                        .then(this.searchOperationAdapter.update(tenant, j))
                                        .thenReturn(j)
                        )
        );
    }

    /**
     * ADR 0119 (2026-12-10) : un PATCH de {@code options.adopt.client_namespaces} réécrit la NetworkPolicy du cluster adopté,
     * AVANT la ligne (un cluster qui refuse laisse la ligne telle quelle, le PATCH rejoué voit encore la différence).
     */
    private Mono<Void> updateAdoptedClients(Tenant tenant, DataWarehouse old, DataWarehouse updated) {
        if (!isAdoptedCluster(old) || !(old.getOptions() instanceof PostgreSQLOptions before)
                || !(updated.getOptions() instanceof PostgreSQLOptions after)
                || before.getAdopt() == null || after.getAdopt() == null
                || before.getAdopt().clientNamespacesOrEmpty().equals(after.getAdopt().clientNamespacesOrEmpty())) {
            return Mono.empty();
        }
        if (!this.adoptedClusterEnabled || this.managedDatabaseSchedulerAdapter == null) {
            return Mono.error(new FeatureDisabledException(ADOPTED_CLUSTER_FEATURE));
        }
        return this.managedDatabaseSchedulerAdapter.updateAdoptedClients(tenant, updated);
    }

    /**
     * ADR 0119 (2026-12-11) : un PATCH de {@code options.adopt.backup_secret} pose l'identité S3 de sauvegarde dans le CR du
     * cluster adopté, AVANT la ligne (même règle que {@code client_namespaces}).
     */
    private Mono<Void> updateAdoptedBackup(Tenant tenant, DataWarehouse old, DataWarehouse updated) {
        if (!isAdoptedCluster(old) || !(old.getOptions() instanceof PostgreSQLOptions before)
                || !(updated.getOptions() instanceof PostgreSQLOptions after)
                || before.getAdopt() == null || after.getAdopt() == null
                || Objects.equals(StringUtils.trimToNull(before.getAdopt().getBackupSecret()), StringUtils.trimToNull(after.getAdopt().getBackupSecret()))) {
            return Mono.empty();
        }
        if (!this.adoptedClusterEnabled || this.managedDatabaseSchedulerAdapter == null) {
            return Mono.error(new FeatureDisabledException(ADOPTED_CLUSTER_FEATURE));
        }
        return this.managedDatabaseSchedulerAdapter.updateAdoptedBackup(tenant, updated);
    }

    /** Le premier champ de déploiement qu'un PATCH change sur une base gérée, ou {@code null}. */
    static String managedDatabaseChange(DataWarehouse old, DataWarehouse updated) {
        ExternalDataWarehouseOptions before = (ExternalDataWarehouseOptions) old.getOptions();
        ExternalDataWarehouseOptions after = (ExternalDataWarehouseOptions) updated.getOptions();
        if (!Objects.equals(old.getInfrastructureId(), updated.getInfrastructureId())) {
            return "infrastructure_id";
        }
        if (!Objects.equals(before.getHost(), after.getHost())) {
            return "host";
        }
        if (!Objects.equals(before.getPort(), after.getPort())) {
            return "port";
        }
        if (!Objects.equals(before.getDatabase(), after.getDatabase())) {
            return "database";
        }
        if (!Objects.equals(before.getInstanceType(), after.getInstanceType())) {
            return "instance_type";
        }
        if (!Objects.equals(before.getStorageSize(), after.getStorageSize())) {
            return "storage_size";
        }
        if (!Objects.equals(before.getStorageClass(), after.getStorageClass())) {
            return "storage_class";
        }
        if (!Objects.equals(before.getTlsCertificate(), after.getTlsCertificate())) {
            return "tls_certificate";
        }
        return null;
    }

    /**
     * ADR 0100, lot 2 : sur un {@code trino} ou un {@code starburst}, l'hôte, le port et le certificat sont ceux que le
     * serveur a posés (ce qui fait d'un {@code trino} un moteur dédié) ; sur un moteur dédié, son déploiement non plus.
     * Le premier champ qu'un PATCH change, ou {@code null}.
     */
    static String sqlEngineChange(DataWarehouse old, DataWarehouse updated) {
        if (!(old.getOptions() instanceof TrinoOptions || old.getOptions() instanceof StarburstOptions)
                || !(updated.getOptions() instanceof ManagedDataWarehouseOptions after)) {
            return null;
        }
        ManagedDataWarehouseOptions before = (ManagedDataWarehouseOptions) old.getOptions();
        if (!Objects.equals(before.getHost(), after.getHost())) {
            return "host";
        }
        if (!Objects.equals(before.getPort(), after.getPort())) {
            return "port";
        }
        if (!Objects.equals(before.getTlsCertificate(), after.getTlsCertificate())) {
            return "tls_certificate";
        }
        // ADR 0104 : l'infrastructure d'un trino ou d'un starburst ne change jamais par PATCH, dans aucun sens — un Trino
        // dédié qui la perdrait retomberait sur le Trino de la plateforme, un schéma de la plateforme qui en gagnerait
        // une se dirait dédié sans qu'aucun moteur n'ait été déployé.
        if (!Objects.equals(StringUtils.trimToNull(old.getInfrastructureId()), StringUtils.trimToNull(updated.getInfrastructureId()))) {
            return "infrastructure_id";
        }
        if (!isDedicatedSqlEngine(old)) {
            return null;
        }
        if (!Objects.equals(before.getInstanceType(), after.getInstanceType())) {
            return "instance_type";
        }
        if (before instanceof TrinoOptions b && after instanceof TrinoOptions a) {
            if (!Objects.equals(b.getNumberWorkers(), a.getNumberWorkers())) {
                return "number_workers";
            }
            if (!Objects.equals(b.getHiveCatalog(), a.getHiveCatalog())) {
                return "hive_catalog";
            }
            if (!Objects.equals(b.getCoordinatorInstanceType(), a.getCoordinatorInstanceType())
                    || !Objects.equals(b.getWorkerInstanceType(), a.getWorkerInstanceType())) {
                return "instance_type";
            }
        }
        if (before instanceof StarburstOptions b && after instanceof StarburstOptions a) {
            if (!Objects.equals(b.getNumberWorkers(), a.getNumberWorkers())) {
                return "number_workers";
            }
            if (!Objects.equals(b.getCoordinatorInstanceType(), a.getCoordinatorInstanceType())
                    || !Objects.equals(b.getWorkerInstanceType(), a.getWorkerInstanceType())) {
                return "instance_type";
            }
        }
        return null;
    }

    private Mono<Void> update(Tenant tenant, DataWarehouse newDataWarehouse) {
        if (MANAGED.equals(newDataWarehouse.getType()) && isStarburst(newDataWarehouse) && !isDedicatedSqlEngine(newDataWarehouse)) {
            return this.dataWarehouseSchedulerAdapter.update(tenant, newDataWarehouse);
        } else {
            return Mono.empty();
        }
    }

    @Override
    public Mono<DataWarehouse> deleteDataWarehouseById(Tenant tenant, String id) {
        return deleteDataWarehouseById(tenant, id, false);
    }

    /**
     * {@code purge} : retire aussi les volumes d'une base gérée (sinon ils sont gardés, ADR 0100). Les objets du cluster
     * partent AVANT la ligne : un cluster qui refuse laisse l'entrepôt, qu'on peut supprimer à nouveau.
     */
    @Override
    public Mono<DataWarehouse> deleteDataWarehouseById(Tenant tenant, String id, boolean purge) {
        return this.rbacService.doIfPermission(tenant, CommonActions.DATAWAREHOUSE, id, CommonActions.DATAWAREHOUSE_DELETE,
                this.dataWarehouseRepositoryAdapter.findDataWarehouseById(tenant, id)
                        .flatMap(dataWarehouse -> migrationSecretIdOf(tenant, dataWarehouse).flatMap(migrationId -> deleteManagedDatabase(tenant, dataWarehouse, purge)
                                .then(Mono.defer(() -> deleteDedicatedSqlEngine(tenant, dataWarehouse)))
                                .then(Mono.defer(() -> this.dataWarehouseRepositoryAdapter.deleteDataWarehouse(tenant, dataWarehouse)))
                                // Le secret tenu du compte de migration, purge ou non, APRÈS la ligne (revue du 2026-11-12) : une
                                // ligne qui reste ne pointe jamais vers un secret disparu ; sans ligne, personne ne l'ouvrirait plus
                                // (un volume réadopté reçoit un compte neuf : le conteneur accounts le réaligne sur SON Secret).
                                .then(Mono.defer(() -> dropMigrationSecret(tenant, dataWarehouse, migrationId.orElse(null))))
                                .then(delete(tenant, dataWarehouse))
                                .then(this.searchOperationAdapter.delete(tenant, dataWarehouse))
                                .then(this.quotaManagerInputPort.incrementOrDecrementValueForQuota(tenant, Quotas.DATAWAREHOUSES_MAX, -1))
                                .then(createUsage(tenant, dataWarehouse))
                                .thenReturn(dataWarehouse)
                        )))
                // Dette 17 : les affectations portées par la ressource partent avec elle.
                .flatMap(deleted -> this.rbacService.forgetResource(tenant, CommonActions.DATAWAREHOUSE, deleted.getId()).thenReturn(deleted))
                // ADR 0108 : sa connexion de la plateforme et le secret de celle-ci aussi.
                .flatMap(deleted -> ManagedConnectionHooks.forget(this.managedConnections, tenant, ManagedResource.DATAWAREHOUSE, deleted.getId()).thenReturn(deleted));
    }

    /** La connexion de la plateforme de chaque entrepôt géré (ADR 0108) ; absente des tests qui construisent ce gestionnaire à la main. */
    private org.springframework.beans.factory.ObjectProvider<graal.systems.system.port.ManagedConnectionsInputPort> managedConnections;

    @Autowired(required = false)
    void setManagedConnections(org.springframework.beans.factory.ObjectProvider<graal.systems.system.port.ManagedConnectionsInputPort> managedConnections) {
        this.managedConnections = managedConnections;
    }

    /**
     * Pas de transaction englobante (revue de #466) : la reprise passe les quotas sous le verrou du locataire dans une
     * transaction COURTE ({@link #admitIfStopped}), le TLS d'une base du lot 1 écrit sa ligne dans la sienne
     * ({@link #ensureTls}), et les appels au cluster (Secret, rollout, mise à l'échelle) se font hors de toute
     * transaction — une connexion R2DBC n'attend jamais l'apiserver.
     */
    @Override
    public Mono<DataWarehouse> startDataWarehouse(Tenant tenant, String id) {
        return onManagedDatabase(tenant, id, true);
    }

    @Override
    public Mono<DataWarehouse> stopDataWarehouse(Tenant tenant, String id) {
        return onManagedDatabase(tenant, id, false);
    }

    /** La fonction que nomme le 501 de la rotation d'un moteur en marche quand elle est coupée par configuration. */
    public static final String ENGINE_ROTATION_FEATURE = "datawarehouse.engine-rotation";

    /** ADR 0113, suite 3 : {@code POST /datawarehouses/{id}/rotate} (vrai par défaut ; faux = 501 {@value #ENGINE_ROTATION_FEATURE}). */
    @Setter
    @Value("${graal.datawarehouse.managed.engine-rotation.enabled:true}")
    private boolean engineRotationEnabled = true;

    /**
     * ADR 0113, suite 3 : les secrets d'un Trino dédié EN MARCHE (secret Polaris du moteur, comptes {@code graal_writer} et
     * {@code graal_reader}) tournent — génération montée, Secret réécrit, coordinateur et workers redémarrés. Ordre : fonction
     * coupée (501), droit {@code /datawarehouse/edit} (403), entrepôt (404), puis 400 {@code DATAWAREHOUSE_INVALID} si ce
     * n'est pas un Trino dédié ou s'il n'est pas {@code running} (un moteur arrêté tourne à son {@code start}) ; 409
     * {@code DATAWAREHOUSE_ROTATION_IN_PROGRESS} s'il est {@code starting} (rotation ou redémarrage en cours) ou si une
     * rotation concurrente l'emporte.
     */
    @Override
    public Mono<DataWarehouse> rotateDataWarehouse(Tenant tenant, String id) {
        if (!this.engineRotationEnabled) {
            return Mono.error(new FeatureDisabledException(ENGINE_ROTATION_FEATURE));
        }
        return this.rbacService.doIfPermission(tenant, CommonActions.DATAWAREHOUSE, id, CommonActions.DATAWAREHOUSE_EDIT,
                this.dataWarehouseRepositoryAdapter.findDataWarehouseById(tenant, id)
                        .flatMap(dataWarehouse -> {
                            if (!DataWarehouseEngines.isDedicatedTrino(dataWarehouse)) {
                                return Mono.error(StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException(
                                        "only a dedicated trino can be rotated"));
                            }
                            if (this.managedSqlEngineSchedulerAdapter == null) {
                                return Mono.error(new FeatureDisabledException(DEDICATED_TRINO_FEATURE));
                            }
                            return this.managedSqlEngineSchedulerAdapter.findStatus(tenant, dataWarehouse)
                                    .defaultIfEmpty(UNKNOWN)
                                    .flatMap(status -> "starting".equals(status)
                                            // Un redémarrage en cours (une rotation qui vient d'être acceptée, une reprise) : 409, à rejouer.
                                            ? Mono.<DataWarehouse>error(StandardErrorCodes.DATAWAREHOUSE_ROTATION_IN_PROGRESS.conflict(id))
                                            : !"running".equals(status)
                                            ? Mono.<DataWarehouse>error(StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException(
                                            "only a running engine can be rotated (it is " + status + "); a stopped engine is rotated by POST /datawarehouses/{id}/start"))
                                            : this.managedSqlEngineSchedulerAdapter.rotate(tenant, dataWarehouse, readOnlyPassword(tenant, dataWarehouse))
                                            .thenReturn(dataWarehouse));
                        }));
    }

    /**
     * Le mot de passe du compte en lecture seule d'un moteur dédié, ouvert sous l'identité système SEULEMENT si l'adaptateur
     * s'y abonne (réécriture de {@code password.db} à une rotation) ; vide sans secret scellé.
     */
    private Mono<String> readOnlyPassword(Tenant tenant, DataWarehouse dataWarehouse) {
        return Mono.defer(() -> engineSecret(tenant, dataWarehouse))
                .filter(secret -> secret.getData() != null)
                .map(secret -> new String(Base64.getDecoder().decode(secret.getData()), StandardCharsets.UTF_8));
    }

    private Mono<DataWarehouse> onManagedDatabase(Tenant tenant, String id, boolean start) {
        return this.rbacService.doIfPermission(tenant, CommonActions.DATAWAREHOUSE, id, CommonActions.DATAWAREHOUSE_EDIT,
                this.dataWarehouseRepositoryAdapter.findDataWarehouseById(tenant, id)
                        .flatMap(dataWarehouse -> {
                            if (isDedicatedSqlEngine(dataWarehouse)) {
                                if (this.managedSqlEngineSchedulerAdapter == null) {
                                    return Mono.error(new FeatureDisabledException(isStarburst(dataWarehouse) ? STARBURST_FEATURE : DEDICATED_TRINO_FEATURE));
                                }
                                return (start
                                        ? admitIfStopped(tenant, dataWarehouse).then(Mono.defer(() -> this.managedSqlEngineSchedulerAdapter.start(tenant, dataWarehouse,
                                        readOnlyPassword(tenant, dataWarehouse))))
                                        : this.managedSqlEngineSchedulerAdapter.stop(tenant, dataWarehouse)
                                        // Noté APRÈS l'arrêt réussi : l'entrepôt ne sort des quotas qu'arrêté.
                                        .then(Mono.defer(() -> this.dataWarehouseRepositoryAdapter.markDataWarehouseStopped(tenant, dataWarehouse.getId(), true))))
                                        .thenReturn(dataWarehouse);
                            }
                            if (!isManagedDatabase(dataWarehouse)) {
                                return Mono.error(StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException(
                                        "only a managed postgresql, mysql, mariadb, a dedicated trino or a starburst datawarehouse can be started or stopped"));
                            }
                            if (this.managedDatabaseSchedulerAdapter == null) {
                                return Mono.error(new FeatureDisabledException(MANAGED_DATABASE_FEATURE));
                            }
                            return (start
                                    // TLS d'abord (cluster hors transaction, puis la ligne), quotas ensuite (transaction
                                    // courte), mise à l'échelle enfin : un quota refusé laisse une base arrêtée mais en TLS.
                                    ? ensureTls(tenant, dataWarehouse)
                                    // Le compte de migration d'une base créée avant lui (addendum du 2026-11-12), même règle.
                                    .then(Mono.defer(() -> ensureMigrationAccount(tenant, dataWarehouse)))
                                    .then(Mono.defer(() -> admitIfStopped(tenant, dataWarehouse)))
                                    .then(Mono.defer(() -> this.managedDatabaseSchedulerAdapter.start(tenant, dataWarehouse)))
                                    : this.managedDatabaseSchedulerAdapter.stop(tenant, dataWarehouse)
                                    .then(Mono.defer(() -> this.dataWarehouseRepositoryAdapter.markDataWarehouseStopped(tenant, dataWarehouse.getId(), true))))
                                    .thenReturn(dataWarehouse);
                        }));
    }

    /**
     * Un moteur SQL dédié : ses objets partent, puis le secret scellé (aucun volume ne garde de données à rouvrir avec
     * ce mot de passe). Un coffre injoignable ne laisse pas l'entrepôt à moitié supprimé : l'échec est journalisé.
     */
    private Mono<Void> deleteDedicatedSqlEngine(Tenant tenant, DataWarehouse dataWarehouse) {
        if (!isDedicatedSqlEngine(dataWarehouse)) {
            return Mono.empty();
        }
        if (this.managedSqlEngineSchedulerAdapter == null) {
            return Mono.error(new FeatureDisabledException(isStarburst(dataWarehouse) ? STARBURST_FEATURE : DEDICATED_TRINO_FEATURE));
        }
        String sealedId = dataWarehouse.getPassword();
        Mono<Void> cluster = this.managedSqlEngineSchedulerAdapter.delete(tenant, dataWarehouse);
        if (StringUtils.isBlank(sealedId)) {
            return cluster;
        }
        return cluster.then(Mono.defer(() -> SystemAuthentications.runAsSystem(
                        this.secretManagerInputPort.deleteSecretById(tenant, sealedId), tenant.getId(), this.issuerOrigin)
                .onErrorResume(e -> {
                    log.error("Entrepôt {} : secret scellé {} non retiré après la suppression", dataWarehouse.getId(), sealedId, e);
                    return Mono.empty();
                }))).then();
    }

    private Mono<Void> deleteManagedDatabase(Tenant tenant, DataWarehouse dataWarehouse, boolean purge) {
        if (!isManagedDatabase(dataWarehouse)) {
            return Mono.empty();
        }
        if (this.managedDatabaseSchedulerAdapter == null) {
            return Mono.error(new FeatureDisabledException(MANAGED_DATABASE_FEATURE));
        }
        // Le secret tenu du compte de migration part APRÈS la ligne (deleteDataWarehouseById), purge ou non.
        Mono<Void> cluster = this.managedDatabaseSchedulerAdapter.delete(tenant, dataWarehouse, purge);
        if (!purge) {
            // Sans purge, le volume reste (Retain) et le Secret Kubernetes part avec le StatefulSet : le mot de passe
            // scellé dans le coffre (celui du compte en LECTURE SEULE) est alors la SEULE copie de celui qui ouvre ce volume
            // (les moteurs gardent les comptes des données déjà initialisées). On le garde donc, étiqueté `datawarehouse=<id>`.
            // Dette : le mot de passe du superutilisateur n'existe que dans le Secret Kubernetes, qui part avec le StatefulSet.
            return cluster;
        }
        // Purge : le volume part aussi, plus rien ne s'ouvre avec ce mot de passe. Un coffre injoignable ne doit pas
        // laisser l'entrepôt à moitié supprimé : la ligne part, l'échec est journalisé avec l'identifiant du secret.
        String sealedId = dataWarehouse.getPassword();
        if (StringUtils.isBlank(sealedId)) {
            return cluster;
        }
        return cluster.then(Mono.defer(() -> SystemAuthentications.runAsSystem(
                        this.secretManagerInputPort.deleteSecretById(tenant, sealedId), tenant.getId(), this.issuerOrigin)
                .onErrorResume(e -> {
                    log.error("Entrepôt {} : secret scellé {} non retiré après la purge", dataWarehouse.getId(), sealedId, e);
                    return Mono.empty();
                }))).then();
    }

    /**
     * Seul Starburst (legacy, sous licence) a un déploiement à supprimer. Le schéma d'un entrepôt
     * {@code trino} est CONSERVÉ : ses tables sont des données du locataire, pas une ressource de
     * l'entrepôt — les supprimer demande un geste explicite (DROP), pas un effet de bord.
     */
    private Mono<Void> delete(Tenant tenant, DataWarehouse dataWarehouse) {
        if (MANAGED.equals(dataWarehouse.getType()) && isStarburst(dataWarehouse) && !isDedicatedSqlEngine(dataWarehouse)) {
            return this.dataWarehouseSchedulerAdapter.delete(tenant, dataWarehouse);
        } else {
            return Mono.just(dataWarehouse).then();
        }
    }

    /** La DERNIÈRE période de l'entrepôt géré, à sa suppression (2026-10-26) : voir {@link UsagePeriods}. */
    private Mono<Void> createUsage(Tenant tenant, DataWarehouse dataWarehouse) {
        // Le Trino de la plateforme n'a aucune instance dédiée : rien à facturer à la suppression.
        if (!(MANAGED.equals(dataWarehouse.getType()) && (isStarburst(dataWarehouse) || isDedicatedSqlEngine(dataWarehouse)))) {
            return Mono.empty();
        }
        return UsagePeriods.close(this.usagePeriodRepositoryAdapter, this.usageRepositoryAdapter, tenant,
                UsagePeriods.dataWarehouse(dataWarehouse), this.instantFactory.now());
    }

    /** Jusqu'où chaque ressource a été facturée (2026-10-26) ; absent des tests qui construisent ce gestionnaire à la main. */
    private graal.systems.system.adapter.UsagePeriodRepositoryAdapter usagePeriodRepositoryAdapter;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setUsagePeriodRepositoryAdapter(graal.systems.system.adapter.UsagePeriodRepositoryAdapter usagePeriodRepositoryAdapter) {
        this.usagePeriodRepositoryAdapter = usagePeriodRepositoryAdapter;
    }

    public static Map<String, Integer> getInstanceTypesForManagedDataWarehouse(DataWarehouse dataWarehouse) {
        Map<String, Integer> list = new HashMap<>();
        ManagedDataWarehouseOptions options = (ManagedDataWarehouseOptions) dataWarehouse.getOptions();
        // S0 : switch à patrons (avant-première JDK 17) réécrit en instanceof, comportement identique.
        if (options instanceof TrinoOptions o) {
            list.compute(o.getWorkerInstanceType(), (k, n) -> zeroIfNull(n) + zeroIfNull(o.getNumberWorkers()));
            list.compute(o.getCoordinatorInstanceType(), (k, n) -> zeroIfNull(n) + 1);
        } else if (options instanceof StarburstOptions o) {
            list.compute(o.getWorkerInstanceType(), (k, n) -> zeroIfNull(n) + zeroIfNull(o.getNumberWorkers()));
            list.compute(o.getCoordinatorInstanceType(), (k, n) -> zeroIfNull(n) + 1);
            list.compute(o.getDatabaseInstanceType(), (k, n) -> zeroIfNull(n) + 1);
        }
        // ADR 0100, lot 2 : un moteur dédié n'a plus de base de métadonnées (type absent), et zéro worker est permis.
        list.remove(null);
        list.values().removeIf(n -> n == null || n <= 0);
        return list;
    }

    private static int zeroIfNull(Integer n) {
        return n == null ? 0 : n.intValue();
    }
}

