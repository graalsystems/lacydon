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

import graal.systems.security.rbac.ReadableRows;
import java.util.function.Function;
import graal.systems.core.extension.DatabaseKind;
import graal.systems.core.catalog.TableEngine;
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

    /** Cap on the rows of a result page ({@code limit} in the contract). */
    @Setter
    @Value("${graal.datawarehouse.query.max-rows:1000}")
    private int maxRows = 1000;

    /** Origin of the system identity issuer (reading the secret of an external engine). */
    @Setter
    @Value("${keycloak.issuers:}")
    private String issuerOrigin;

    public static final int DEFAULT_QUERY_LIMIT = 100;

    /** The feature named by the 501 of a Starburst warehouse (creation, query). */
    public static final String STARBURST_FEATURE = "datawarehouse.starburst";

    /**
     * A {@code trino} warehouse WITHOUT a dedicated engine: a schema of the PLATFORM's Trino (D-O12). Since
     * ADR 0100 (lot 2), a {@code trino} created with an infrastructure is a DEDICATED Trino
     * ({@link DataWarehouseEngines}).
     */
    static boolean isPlatformTrino(DataWarehouse dataWarehouse) {
        return DataWarehouseEngines.isPlatformTrino(dataWarehouse);
    }

    /** A dedicated Trino or a Starburst, deployed by graal in the tenant's namespace (ADR 0100, lot 2). */
    static boolean isDedicatedSqlEngine(DataWarehouse dataWarehouse) {
        return DataWarehouseEngines.isDedicatedSqlEngine(dataWarehouse);
    }

    /** The feature named by the 501 of a dedicated Trino when its deployment is not wired. */
    public static final String DEDICATED_TRINO_FEATURE = "datawarehouse.trino-dedicated";

    /**
     * The feature named by the 501 of a managed {@code trino} created WITHOUT infrastructure (ADR 0104, lot 1):
     * there is no platform Trino anymore, a Trino is dedicated and instantiated by the customer. Existing
     * schemas remain readable, queryable and deletable until their migration (lot 3).
     */
    public static final String PLATFORM_TRINO_FEATURE = "datawarehouse.trino-platform";

    /** The catalog's view of who reads which table (ADR 0131); absent: nobody reads less than the whole lake. */
    private ReadableTablesAdapter readableTables;

    @Autowired(required = false)
    void setReadableTables(ReadableTablesAdapter readableTables) {
        this.readableTables = readableTables;
    }

    /** The engine catalog of the tenant's lake, as {@code JdbcDataWarehouseSqlAdapter} names it. */
    @Value("${graal.datawarehouse.trino.catalog:iceberg}")
    private String lakeCatalog = "iceberg";

    static boolean isStarburst(DataWarehouse dataWarehouse) {
        return dataWarehouse.getOptions() instanceof StarburstOptions;
    }

    @Override
    public Flux<Table> findTablesForDataWarehouse(Tenant tenant, DataWarehouse dataWarehouse) {
        if (isStarburst(dataWarehouse) && !isDedicatedSqlEngine(dataWarehouse)) {
            // A legacy Starburst (public URL, Ingress): no path of it exists anymore (debt 53).
            return Flux.error(new FeatureDisabledException(STARBURST_FEATURE));
        }
        String missing = this.dataWarehouseSqlAdapter.missingFeature(dataWarehouse);
        if (missing != null) {
            return Flux.error(new FeatureDisabledException(missing));
        }
        Flux<Table> tables = engineSecret(tenant, dataWarehouse)
                .map(Optional::of)
                .defaultIfEmpty(Optional.empty())
                .flatMapMany(password -> this.dataWarehouseSqlAdapter.findTables(tenant, dataWarehouse, password.orElse(null)))
                .onErrorResume(e -> stateInsteadOf(tenant, dataWarehouse, e).flatMapMany(Flux::error));
        if (!DataWarehouseEngines.isDedicatedTrino(dataWarehouse)) {
            return tables;
        }
        // ADR 0131: the list follows the SQL rule. A partial reader gets the catalog's list, not the engine's.
        return ifLakeReader(tenant, tables.collectList(), readable -> Mono.just(readable.stream()
                .filter(t -> this.lakeCatalog.equals(t.catalog()))
                .sorted(java.util.Comparator.comparing(TableEngine::namespace).thenComparing(TableEngine::name))
                .map(t -> {
                    Table table = new Table();
                    table.setName(t.catalog() + "." + t.namespace() + "." + t.name());
                    return table;
                })
                .toList()))
                .flatMapIterable(list -> list);
    }

    /** What the client advises to wait before replaying a query refused because the engine is starting. */
    static final int STARTING_RETRY_AFTER_SECONDS = 10;

    /** The failures that say nothing about the query when the warehouse itself does not run. */
    private static final java.util.Set<String> FAILURES_OF_A_WAREHOUSE_THAT_DOES_NOT_RUN = java.util.Set.of(
            StandardErrorCodes.DATAWAREHOUSE_QUERY_FAILED.getCode(), StandardErrorCodes.DATAWAREHOUSE_UNAVAILABLE.getCode());

    /**
     * Measured on dev on 2026-10-31: in the FIRST seconds after {@code POST …/start}, before the coordinator pod
     * exists (connection refused, Service without endpoint), the query failed with 400
     * {@code DATAWAREHOUSE_QUERY_FAILED} although the warehouse was already "starting". The SQL adapter cannot
     * know it ({@code /v1/info} does not answer either); the cluster can. After an ordinary failure
     * ({@code QUERY_FAILED}, {@code UNAVAILABLE}) of a warehouse whose pods the platform runs, its state is read back:
     * "starting" → 503 {@code DATAWAREHOUSE_STARTING} + {@code Retry-After}, like the startup seen by {@code /v1/info}
     * (#484); "stopped" → 409 {@code DATAWAREHOUSE_STOPPED}, instead of a refused connection to an internal address.
     * Otherwise, the failure as is (a wrong query on a started engine remains a 400). The state is only
     * read AFTER a failure: no cost on the happy path.
     */
    Mono<Throwable> stateInsteadOf(Tenant tenant, DataWarehouse dataWarehouse, Throwable e) {
        if (e instanceof ServiceUnavailableException || !(e instanceof InternalException ie) || ie.getError() == null
                || !FAILURES_OF_A_WAREHOUSE_THAT_DOES_NOT_RUN.contains(ie.getError().getCode())) {
            return Mono.just(e);
        }
        return Mono.defer(() -> stateInTheCluster(tenant, dataWarehouse))
                .onErrorReturn(UNKNOWN)
                .defaultIfEmpty(UNKNOWN)
                .map(status -> switch (status) {
                    case "starting" -> {
                        log.info("Data warehouse {} is starting: query refused with 503 ({})", dataWarehouse.getId(), e.getMessage());
                        yield new ServiceUnavailableException(
                                StandardErrorCodes.DATAWAREHOUSE_STARTING.getError(dataWarehouse.getId(), STARTING_RETRY_AFTER_SECONDS),
                                STARTING_RETRY_AFTER_SECONDS);
                    }
                    case "stopped" -> new ConflictException(StandardErrorCodes.DATAWAREHOUSE_STOPPED.getError(dataWarehouse.getId()));
                    default -> e;
                });
    }

    /** The state of the pods the platform runs for this warehouse; empty for one that runs elsewhere. */
    private Mono<String> stateInTheCluster(Tenant tenant, DataWarehouse dataWarehouse) {
        if (isDedicatedSqlEngine(dataWarehouse)) {
            return this.managedSqlEngineSchedulerAdapter == null ? Mono.empty()
                    : this.managedSqlEngineSchedulerAdapter.findStatus(tenant, dataWarehouse);
        }
        return isManagedDatabase(dataWarehouse) && this.managedDatabaseSchedulerAdapter != null
                ? this.managedDatabaseSchedulerAdapter.findStatus(tenant, dataWarehouse) : Mono.empty();
    }

    /**
     * {@code POST /datawarehouses/{id}/queries} (ADR 0020 §5): a READ statement, a result
     * page. Under {@code /datawarehouse/read} on the warehouse — the permission to read it is the permission to
     * query it. The secret of an external engine is opened under the SYSTEM identity: reading a
     * warehouse does not require being able to read its password, and it never leaves the server.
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
                                .onErrorResume(e -> stateInsteadOf(tenant, dataWarehouse, e).flatMap(Mono::error));
                        if (!DataWarehouseEngines.isDedicatedTrino(dataWarehouse)) {
                            return run;
                        }
                        return ifLakeReader(tenant, run, readable -> engineSecret(tenant, dataWarehouse)
                                .map(Optional::of)
                                .defaultIfEmpty(Optional.empty())
                                .flatMap(password -> this.dataWarehouseSqlAdapter.queryRestricted(tenant, dataWarehouse, password.orElse(null),
                                        statement, page, size, readable))
                                .onErrorResume(e -> stateInsteadOf(tenant, dataWarehouse, e).flatMap(Mono::error)));
                    }));
        });
    }

    /**
     * A dedicated Trino reads the lake ({@code iceberg} catalog) under the ENGINE's principal, not the caller's:
     * {@code /datawarehouse/read} says nothing about the permission to read the tables (ADR 0113). With
     * {@code /catalog/read} on the tenant, {@code run} as it is, at the cost of that one check. Without it, the
     * tables the caller reads (ADR 0131) go to {@code restricted}; none at all: 403.
     */
    <T> Mono<T> ifLakeReader(Tenant tenant, Mono<T> run, Function<Set<TableEngine>, Mono<T>> restricted) {
        return this.rbacService.hasPermission(tenant, CommonActions.TENANT, tenant.getId(), CommonActions.CATALOG_READ)
                .flatMap(wholeLake -> wholeLake ? run : readableTables(tenant).flatMap(readable -> readable.isEmpty()
                        // Known to be refused: this records the refusal and builds the usual 403.
                        ? this.rbacService.doIfPermission(tenant, CommonActions.TENANT, tenant.getId(), CommonActions.CATALOG_READ, run)
                        : restricted.apply(readable)));
    }

    private Mono<Set<TableEngine>> readableTables(Tenant tenant) {
        return this.readableTables == null ? Mono.just(Set.of()) : this.readableTables.readableByCaller(tenant);
    }

    /** The password of an EXTERNAL engine, opened under the system identity; empty for Trino. */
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
        return ReadableRows.ask(this.rbacService, tenant, CommonActions.DATAWAREHOUSE, CommonActions.DATAWAREHOUSE_READ)
                .flatMap(readable -> this.dataWarehouseRepositoryAdapter.findDataWarehouses(tenant, pageable, readable));
    }

    @Override
    public Flux<DataWarehouse> findTenantEngines(Tenant tenant) {
        // Every page: the newest warehouses come first, and the engine is among the oldest.
        return findDataWarehouses(tenant, org.springframework.data.domain.PageRequest.of(0, 200))
                .expand(page -> page.hasNext() ? findDataWarehouses(tenant, page.nextPageable()) : Mono.empty())
                .flatMapIterable(Page::getContent)
                .collectList()
                .flatMapIterable(DataWarehouseEngines::tenantTrinoCandidates);
    }

    /**
     * The tenant's Trino (ADR 0104, lot 2, D3): the OLDEST dedicated Trino whose state is {@code running} (an
     * engine that is starting, stopped or unreachable is discarded), among those the caller can read. Empty if
     * there is none. It serves the SQL editor of the lake, the {@code table} output of SQL jobs, the catalog
     * preview, the assistant and MCP.
     */
    @Override
    public Mono<DataWarehouse> findTenantTrino(Tenant tenant) {
        return findTenantEngines(tenant)
                .concatMap(candidate -> withStatus(tenant, candidate).onErrorResume(e -> Mono.empty()))
                .filter(candidate -> "running".equals(candidate.getStatus()))
                .next();
    }

    /** Wait timeout for the state of ONE warehouse in the list; beyond it, {@code unknown}. */
    @Setter
    @Value("${graal.datawarehouse.list.status-timeout-ms:2000}")
    private long listStatusTimeoutMs = 2000;

    /** Budget of the whole page: once this delay has passed, the states not yet read are {@code unknown}. */
    @Setter
    @Value("${graal.datawarehouse.list.status-budget-ms:4000}")
    private long listStatusBudgetMs = 4000;

    /** States read at the same time for one page (one call to the tenant's cluster each). */
    @Setter
    @Value("${graal.datawarehouse.list.status-concurrency:8}")
    private int listStatusConcurrency = 8;

    /**
     * {@code GET /datawarehouses}: the page, with the state of each warehouse computed as in the detail
     * ({@link #withStatus}). Measured on dev on 2026-11-04: the list returned {@code status: null} for a managed
     * database "running" in the detail (the console showed "Unknown"). Cluster reads go in parallel (at most
     * {@code listStatusConcurrency}, page order kept), each bounded by {@code listStatusTimeoutMs} and all by
     * {@code listStatusBudgetMs}: an unreachable infrastructure returns {@code unknown}, never a blocked list or
     * a
     * 500. No cache: no state cache exists, and a cache would make the list diverge from the detail after a
     * start/stop. The internal bridges ({@code CatalogBridges}, {@code AiBridges}) keep
     * {@link #findDataWarehouses}, without a cluster call.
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

    /**
     * The state of a warehouse of the list: that of the detail, or {@code unknown} if the infrastructure does not
     * answer in time.
     */
    private Mono<DataWarehouse> listedWithStatus(Tenant tenant, DataWarehouse dataWarehouse, long deadline) {
        if (!statusFromInfrastructure(dataWarehouse)) {
            // Schema of the platform's Trino, absent adapter, external warehouse: nothing to wait for.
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

    /** The state is read in the tenant's cluster: managed database, dedicated engine, legacy managed warehouse. */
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

    /** The state (and public URL of a legacy managed warehouse): the SAME rule for the detail and the list. */
    private Mono<DataWarehouse> withStatus(Tenant tenant, DataWarehouse dataWarehouse) {
        if (MANAGED.equals(dataWarehouse.getType()) && isPlatformTrino(dataWarehouse)) {
            // A schema of the platform's Trino: no pod, no public URL.
            dataWarehouse.setStatus(this.dataWarehouseSqlAdapter.isTrinoConfigured() ? "running" : "unavailable");
            return Mono.just(dataWarehouse);
        }
        if (isDedicatedSqlEngine(dataWarehouse)) {
            // The coordinator state; no public URL (no Ingress), no password.
            if (this.managedSqlEngineSchedulerAdapter == null) {
                dataWarehouse.setStatus("unavailable");
                return Mono.just(dataWarehouse);
            }
            // 2026-10-30: "running" for Kubernetes (httpGet /v1/info probe) is not "started"
            // for the engine: as long as /v1/info says "starting":true, the warehouse stays "starting".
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
            // The StatefulSet state; no public URL (nothing is exposed outside the cluster), no password.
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
        // Audit of 2026-10-02 (lot A): the handler had only checked the READ of the warehouse
        // (findDataWarehouseById); writing its changes requires edit.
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
     * Payment method guard — S3, mandatory fix of the plan ({@code docs/relaunch-plan.md}
     * §2: "payment method gate disabled by config in JobManager, around l.308").
     *
     * <p>The legacy required a valid payment method before EVERY run launch, with
     * no switch whatsoever: {@code findFavoriteOrRandomValidPaymentMethod} empty ⇒
     * {@code NO_VALID_PAYMENT_METHOD}. The v1 scope removes Stripe and billing; the
     * only remaining adapter is a Feign client looping back to itself. As it stood, every run
     * failed — the guard was not "disabled by config", it was <strong>armed with no
     * way of disarming it</strong>, on a feature that no longer exists.</p>
     *
     * <p>It therefore becomes an explicit flag, <strong>{@code false} by default</strong>,
     * like the rest of the table of {@code backend/FLAGS.md}. The day billing comes back,
     * one line of configuration rearms it, and the check code has not moved.</p>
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
     * {@code @Transactional} (ADR 0100 §4): a managed warehouse goes through the resource quotas under the
     * tenant lock ({@link DataWarehouseQuotaGuard}), held until the commit of the row that makes it count.
     */
    @Override
    @org.springframework.transaction.annotation.Transactional
    public Mono<DataWarehouse> createDataWarehouse(Tenant tenant, DataWarehouse dataWarehouse) {
        if (dataWarehouse.getOptions() == null) {
            return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("options"));
        }
        // What only the server sets on a dedicated engine (host, port, certificate): erased on ANY trino or
        // starburst written by a caller, whatever its type (security review of #439); the deployment puts it back.
        DataWarehouseEngines.clearServerFields(dataWarehouse);
        // ADR 0100, lot 2: a Trino WITH infrastructure, or a Starburst, is a DEDICATED engine in the namespace of a
        // trusted infrastructure of the tenant. ADR 0104, lot 1: a managed Trino WITHOUT infrastructure is no longer
        // a schema of the platform's Trino, it is an explicit 501 (below), before any call to the engine and any
        // write.
        boolean dedicated = MANAGED.equals(dataWarehouse.getType())
                && (dataWarehouse.getOptions() instanceof StarburstOptions
                || dataWarehouse.getOptions() instanceof TrinoOptions && StringUtils.isNotBlank(dataWarehouse.getInfrastructureId()));
        if (MANAGED.equals(dataWarehouse.getType())) {
            String version;
            if (dataWarehouse.getOptions() instanceof TrinoOptions && !dedicated) {
                // ADR 0104 (amends D-O12 and ADR 0020 §3): no more schema created in the platform's Trino, whether it is
                // deployed or not. Nothing is read, written or provisioned: neither Trino, nor Polaris, nor the database.
                return Mono.error(new FeatureDisabledException(PLATFORM_TRINO_FEATURE));
            } else if (dataWarehouse.getOptions() instanceof TrinoOptions) {
                if (this.managedSqlEngineSchedulerAdapter == null) {
                    return Mono.error(new FeatureDisabledException(DEDICATED_TRINO_FEATURE));
                }
                version = UNKNOWN;
            } else if (isAdoptedCluster(dataWarehouse)) {
                // ADR 0119: an existing Zalando cluster taken over as managed (standby). 501 while the flag is off.
                if (!this.adoptedClusterEnabled || this.managedDatabaseSchedulerAdapter == null) {
                    return Mono.error(new FeatureDisabledException(ADOPTED_CLUSTER_FEATURE));
                }
                if (StringUtils.isBlank(dataWarehouse.getInfrastructureId())) {
                    return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("infrastructure_id"));
                }
                version = UNKNOWN;
            } else if (isManagedDatabase(dataWarehouse)) {
                // ADR 0100: postgresql, mysql, mariadb deployed in the namespace of a TRUSTED infrastructure.
                if (this.managedDatabaseSchedulerAdapter == null) {
                    return Mono.error(new FeatureDisabledException(MANAGED_DATABASE_FEATURE));
                }
                if (StringUtils.isBlank(dataWarehouse.getInfrastructureId())) {
                    return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("infrastructure_id"));
                }
                version = UNKNOWN;
            } else if (dataWarehouse.getOptions() instanceof StarburstOptions) {
                // Starburst (ADR 0100, lot 2): 501 as long as the three conditions checked at startup do not hold
                // (image through the Harbor proxy of the Starburst registry, license supplied by the operator, no metastore
                // proxy pulled from docker.io) — debt 53. The legacy deployment (graal-run, docker.io proxy) is dead.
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
            // JDBC driver not found (DB2 without the jar supplied by the operator, ADR 0094): explicit 501, not a 500.
            // A declared kind (ADR 0140) is checked after the permission, with its fields: checkDeclaredKind.
            String missing = dataWarehouse.getOptions() instanceof ModuleOptions ? null : this.dataWarehouseSqlAdapter.missingFeature(dataWarehouse);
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
                                // ADR 0096: /datawarehouse/create on the tenant for a managed warehouse; on the
                                // tenant or on the attached project for a declared external database; /project/edit
                                // to attach it.
                                DataResourceRights.doIfCanCreate(this.rbacService, tenant, CommonActions.DATAWAREHOUSE_CREATE,
                                                MANAGED.equals(dataWarehouse.getType()), dataWarehouse.getLabels(),
                                                Mono.zip(
                                                                // ADR 0083, L0: user labels checked after the permission.
                                                                IdentityUse.check(this.rbacService, tenant, dataWarehouse.getIdentityId())
                                                                        .then(UserLabels.verify(dataWarehouse.getMetadata(), StandardErrorCodes.DATAWAREHOUSE_INVALID))
                                                                        .then(checkDeclaredKind(dataWarehouse))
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

    /** The feature named by the 501 of a managed warehouse when the deployment is not wired. */
    public static final String MANAGED_DATABASE_FEATURE = "datawarehouse.managed-database";

    private static final java.security.SecureRandom RANDOM = new java.security.SecureRandom();
    private static final char[] PASSWORD_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789".toCharArray();
    static final int MANAGED_PASSWORD_LENGTH = 40;

    /** The deployment of managed databases (ADR 0100); absent from the tests that build this manager by hand. */
    private ManagedDatabaseSchedulerAdapter managedDatabaseSchedulerAdapter;

    @Autowired(required = false)
    void setManagedDatabaseSchedulerAdapter(ManagedDatabaseSchedulerAdapter managedDatabaseSchedulerAdapter) {
        this.managedDatabaseSchedulerAdapter = managedDatabaseSchedulerAdapter;
    }

    /** A MANAGED {@code postgresql}, {@code mysql} or {@code mariadb} warehouse (ADR 0100). */
    static boolean isManagedDatabase(DataWarehouse dataWarehouse) {
        return MANAGED.equals(dataWarehouse.getType())
                && (dataWarehouse.getOptions() instanceof PostgreSQLOptions
                || dataWarehouse.getOptions() instanceof MySQLOptions
                || dataWarehouse.getOptions() instanceof MariaDBOptions);
    }

    /**
     * The feature named by the 501 of adopting a Zalando cluster (ADR 0119) when it is switched off by
     * configuration.
     */
    public static final String ADOPTED_CLUSTER_FEATURE = "datawarehouse.adopted-cluster";

    /**
     * ADR 0119: adopting an existing Zalando cluster and promoting it (false by default; false = 501
     * {@value #ADOPTED_CLUSTER_FEATURE}).
     */
    @Setter
    @Value("${graal.datawarehouse.managed.adopted-cluster.enabled:false}")
    private boolean adoptedClusterEnabled;

    private static final tools.jackson.databind.json.JsonMapper CREDENTIALS_JSON = tools.jackson.databind.json.JsonMapper.builder().build();

    /** A MANAGED warehouse whose engine is an adopted Zalando cluster in standby (ADR 0119). */
    static boolean isAdoptedCluster(DataWarehouse dataWarehouse) {
        return MANAGED.equals(dataWarehouse.getType())
                && dataWarehouse.getOptions() instanceof PostgreSQLOptions postgres && postgres.isAdopted();
    }

    /**
     * The JSON of the tenant secret (keys {@code s3_access_key}, {@code s3_secret_key},
     * {@code postgres_password}, {@code standby_password}, {@code read_only_user}, {@code read_only_password}),
     * opened UNDER THE CALLER'S IDENTITY: whoever does not have the permission to read this secret does not
     * engage it in a cluster. Absent: 400.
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
                        // Never the content in the message.
                        return Mono.error(StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException("adopt.credentials_secret_id: the secret is not a JSON object of strings"));
                    }
                    for (String key : List.of("read_only_user", "read_only_password")) {
                        if (credentials == null || StringUtils.isBlank(credentials.get(key))) {
                            return Mono.error(StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException("adopt.credentials_secret_id: missing key " + key));
                        }
                    }
                    // The account graal reads is READ-ONLY: never a superuser nor the replication account (security review).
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
     * ADR 0119: an adopted Zalando cluster. Same guarantees as {@link #createManagedDatabase} (every refusal
     * BEFORE the vault and the row; the cluster refuses = neither row nor secret), without a migration account
     * or generated TLS (Spilo has its own, {@code require}). The row is marked standby; the sealed secret is the
     * password of the READ-ONLY account of the source, the only one used over JDBC.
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
                                                    log.error("Warehouse {}: row not removed after the adoption failure", dataWarehouse.getId(), cleanup);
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
     * ADR 0119, {@code POST /datawarehouses/{id}/promote}: the standby becomes writable (IRREVERSIBLE: no going
     * back to replay). Order: feature switched off (501), permission {@code /datawarehouse/edit} (403),
     * warehouse (404), 400 if it is not an adopted cluster, 409 {@code DATAWAREHOUSE_NOT_STANDBY} if it no
     * longer is. The cluster first, the row next: if the row fails, a second call (409 or replay) is harmless,
     * the CR already being without {@code standby}.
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

    /** The feature named by the 501 of the major upgrade when the managed database adapter is missing. */
    public static final String MANAGED_UPGRADE_FEATURE = "datawarehouse.managed-upgrade";

    /**
     * Follow-up interval of a major upgrade of a managed database
     * (graal.datawarehouse.managed.upgrade.poll-seconds).
     */
    @Setter
    @Value("${graal.datawarehouse.managed.upgrade.poll-seconds:10}")
    private long upgradePollSeconds = 10;

    /**
     * Maximum duration of a follow-up (hours); once passed, the upgrade continues on the cluster and a new call
     * resumes the follow-up.
     */
    @Setter
    @Value("${graal.datawarehouse.managed.upgrade.follow-hours:14}")
    private long upgradeFollowHours = 14;

    /**
     * The upgrades that THIS instance follows (only one follow-up per warehouse; a restart is caught up by a new
     * call).
     */
    private final java.util.Set<String> upgradesFollowed = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * ADR 0100 (addendum "major upgrade") and ADR 0119, {@code POST /datawarehouses/{id}/upgrade}: upgrades the
     * PostgreSQL major of the warehouse to the one the platform deploys (image
     * {@code managed.images.postgresql}, or {@code zalando.default-version} of an adopted cluster). Order:
     * permission {@code /datawarehouse/edit} (403), warehouse (404), 400 if it is not a managed PostgreSQL,
     * explicit 409 {@code DATAWAREHOUSE_UPGRADE_REFUSED} (still in standby, without a backup archive, stopped,
     * already at the target, upgrade already in progress). A managed database is STOPPED then copied into a new
     * directory of its volume; an adopted database is upgraded by the operator. Returns as soon as the upgrade
     * is started: the state is read through {@code GET} ({@code starting} during the copy, {@code failed} if it
     * failed), and this instance follows the copy until the switchover.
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
        log.info("Warehouse {}: major upgrade, phase {}", dataWarehouse.getId(), phase);
        return switch (phase) {
            case "switched", "upgrading" -> inTransaction(this.dataWarehouseRepositoryAdapter.updateDataWarehouse(tenant, dataWarehouse)).then();
            case "failed" -> Mono.empty();
            // The follow-up runs outside the request: it takes over the caller's Reactor context (identity,
            // permissions), failing which each of its reads (the warehouse infrastructure) returned "not found" and the
            // copy was never switched over.
            default -> Mono.deferContextual(ctx -> {
                followUpgrade(tenant, dataWarehouse, ctx);
                return Mono.<Void>empty();
            });
        };
    }

    /**
     * Follows a copy until the switchover (or failure): one step every {@code poll-seconds}, the row updated at the
     * end.
     */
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
                .subscribe(phase -> log.info("Warehouse {}: upgrade tracking finished ({})", dataWarehouse.getId(), phase),
                        e -> log.warn("Warehouse {}: upgrade tracking interrupted ({}); a new upgrade call resumes it",
                                dataWarehouse.getId(), e.toString()));
    }

    /** Internal signal of the follow-up: the upgrade is not finished. */
    private static final class UpgradePending extends RuntimeException {
        UpgradePending() {
            super("upgrade pending", null, false, false);
        }
    }

    /** An alphanumeric password drawn from {@link java.security.SecureRandom} (no character to escape in a JDBC URL). */
    static String generatePassword() {
        char[] password = new char[MANAGED_PASSWORD_LENGTH];
        for (int i = 0; i < password.length; i++) {
            password[i] = PASSWORD_ALPHABET[RANDOM.nextInt(PASSWORD_ALPHABET.length)];
        }
        return new String(password);
    }

    /**
     * A managed database: everything that can refuse it (infrastructure, instance type, storage) BEFORE the
     * vault, the row and the cluster; then the password, sealed in the tenant's vault; the row; the deployment.
     * If the cluster refuses, neither the row nor the sealed secret remain.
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
                // ADR 0100 §4: its pods count in runs.cpu.max / runs.memory.max, refused BEFORE the vault and the cluster.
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
                                    // The cluster refused: neither the row nor the sealed secrets remain, with no object behind them.
                                    .onErrorResume(e -> this.dataWarehouseRepositoryAdapter.deleteDataWarehouse(tenant, dataWarehouse)
                                            .onErrorResume(cleanup -> {
                                                log.error("Warehouse {}: row not removed after the deployment failure", dataWarehouse.getId(), cleanup);
                                                return Mono.empty();
                                            })
                                            .then(Mono.defer(() -> dropSealed(tenant, dataWarehouse, sealed.getId(), migrationId)))
                                            .then(Mono.<DataWarehouse>error(e))))
                            // The certificate (public) the deployment has just generated: kept in the row, pinned
                            // by graal-api and returned by GET (ADR 0100, follow-up of lot 1). Same transaction as the row.
                            .flatMap(deployed -> this.dataWarehouseRepositoryAdapter.updateDataWarehouse(tenant, dataWarehouse)
                                    .flatMap(p -> this.dataWarehouseRepositoryAdapter.setMigrationSecretIdIfAbsent(tenant, dataWarehouse.getId(), migrationId).thenReturn(p))
                                    .flatMap(p -> this.quotaManagerInputPort.incrementOrDecrementValueForQuota(tenant, Quotas.DATAWAREHOUSES_MAX, 1).thenReturn(p))
                                    .flatMap(p -> this.searchOperationAdapter.save(tenant, p).thenReturn(p))
                                    // Review of #466: a step AFTER the deployment fails — the transaction cancels the
                                    // row, but StatefulSet, volume and Secrets of the customer namespace would remain with no
                                    // row to find them again. They go (purge: nothing has data yet), then
                                    // the sealed secrets, as when the cluster refuses.
                                    .onErrorResume(e -> undoDeployedDatabase(tenant, dataWarehouse, sealed.getId(), migrationId).then(Mono.<DataWarehouse>error(e))));
                }));
    }

    /**
     * The password of the migration account, sealed as a HELD SECRET
     * ({@link HeldSecrets#DATAWAREHOUSE_MIGRATION_LABEL}): neither {@code /secret/read} nor
     * {@code /secret/delete} opens or removes it, only this manager does.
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

    /** Removes the sealed secrets of a failing creation (that of the read-only account, that of the migration); logs. */
    private Mono<Void> dropSealed(Tenant tenant, DataWarehouse dataWarehouse, String sealedId, String migrationId) {
        Mono<Void> readOnly = sealedId == null ? Mono.empty() : SystemAuthentications.runAsSystem(
                        this.secretManagerInputPort.deleteSecretById(tenant, sealedId), tenant.getId(), this.issuerOrigin)
                .onErrorResume(cleanup -> {
                    log.error("Warehouse {}: sealed secret not removed after the creation failure", dataWarehouse.getId(), cleanup);
                    return Mono.empty();
                })
                .then();
        return readOnly.then(Mono.defer(() -> dropMigrationSecret(tenant, dataWarehouse, migrationId)));
    }

    /**
     * The id of the held secret of the migration account of a MANAGED database, read BEFORE the row is deleted;
     * empty for any other warehouse or if the column is unreadable (logged: the deletion continues).
     */
    private Mono<Optional<String>> migrationSecretIdOf(Tenant tenant, DataWarehouse dataWarehouse) {
        if (!isManagedDatabase(dataWarehouse)) {
            return Mono.just(Optional.empty());
        }
        return Mono.defer(() -> this.dataWarehouseRepositoryAdapter.findMigrationSecretId(tenant, dataWarehouse.getId()))
                .map(Optional::of)
                .defaultIfEmpty(Optional.empty())
                .onErrorResume(e -> {
                    log.error("Warehouse {}: unreadable identifier of the migration secret", dataWarehouse.getId(), e);
                    return Mono.just(Optional.empty());
                });
    }

    /** The held secret of the migration account; a refusing vault does not fail the caller (logged). */
    private Mono<Void> dropMigrationSecret(Tenant tenant, DataWarehouse dataWarehouse, String migrationId) {
        if (StringUtils.isBlank(migrationId)) {
            return Mono.empty();
        }
        return Mono.defer(() -> this.secretManagerInputPort.internalDeleteHeldSecret(tenant, migrationId))
                .onErrorResume(cleanup -> {
                    log.error("Warehouse {}: held secret {} of the migration account not removed", dataWarehouse.getId(), migrationId, cleanup);
                    return Mono.empty();
                })
                .then();
    }

    /**
     * What a managed database creation has set after the deployment: the cluster objects, the row, the sealed
     * secrets.
     */
    private Mono<Void> undoDeployedDatabase(Tenant tenant, DataWarehouse dataWarehouse, String sealedId, String migrationId) {
        return this.managedDatabaseSchedulerAdapter.delete(tenant, dataWarehouse, true)
                .onErrorResume(cleanup -> {
                    log.error("Warehouse {}: cluster objects not removed after the creation failure", dataWarehouse.getId(), cleanup);
                    return Mono.empty();
                })
                .then(Mono.defer(() -> this.dataWarehouseRepositoryAdapter.deleteDataWarehouse(tenant, dataWarehouse)))
                .onErrorResume(cleanup -> {
                    log.error("Warehouse {}: row not removed after the creation failure", dataWarehouse.getId(), cleanup);
                    return Mono.empty();
                })
                .then(Mono.defer(() -> dropSealed(tenant, dataWarehouse, sealedId, migrationId)))
                .then();
    }

    /**
     * The MIGRATION account of a managed database created before it (ADR 0100, addendum of 2026-11-12), set at
     * the next resume like TLS: {@code <svc>-migrate} Secret and {@code accounts} container (the pod restarts
     * once), then the password — the one of the Secret, which wins against two concurrent resumes — sealed as a
     * held secret, and its id written into the row ONLY if there is none (a short transaction); the loser
     * removes its own. A database that already has it: nothing (the container realigns the account at each pod
     * startup).
     */
    private Mono<Void> ensureMigrationAccount(Tenant tenant, DataWarehouse dataWarehouse) {
        if (isAdoptedCluster(dataWarehouse)) {
            // ADR 0119: an adopted cluster has no migration account set by graal.
            return Mono.empty();
        }
        return this.dataWarehouseRepositoryAdapter.findMigrationSecretId(tenant, dataWarehouse.getId())
                .filter(StringUtils::isNotBlank)
                // A column whose held secret is gone (a failure between two writes): emptied, then provisioned again.
                .flatMap(existing -> this.secretManagerInputPort.internalOpenHeldSecret(tenant, existing)
                        .map(secret -> true)
                        .switchIfEmpty(Mono.defer(() -> {
                            log.warn("Warehouse {}: the column cites the migration secret {}, missing from the vault — account set again",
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
     * <p>Order: managed database (otherwise 400), job identity present (400 {@code MISSING_PARAMETER}),
     * {@code /datawarehouse/edit} of this IDENTITY on the warehouse (explicit 400 {@code DATAWAREHOUSE_INVALID}:
     * never the permission of the launcher), account set (explicit 400: {@code POST …/start} sets it), then the
     * held secret opened. Nothing is returned by the API.</p>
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
     * A dedicated SQL engine (ADR 0100, lot 2): everything that can refuse it BEFORE the vault and the cluster;
     * then the password of the READ-ONLY account (the engine's only account), sealed in the tenant's vault —
     * only its bcrypt hash goes to the namespace; the deployment, which puts the certificate (public) into the
     * options; finally the row. The cluster refuses: the sealed secret goes. The row fails: the cluster objects
     * and the secret go.
     */
    private Mono<DataWarehouse> createDedicatedSqlEngine(Tenant tenant, DataWarehouse dataWarehouse) {
        String rawPassword = generatePassword();
        Secret secret = new Secret();
        secret.setDescription("Read-only password for dedicated SQL engine " + dataWarehouse.getName());
        secret.setName("Read-only password for dedicated SQL engine " + dataWarehouse.getName());
        secret.setLabels(Map.of("datawarehouse", dataWarehouse.getId()));
        secret.setData(Base64.getEncoder().encodeToString(rawPassword.getBytes(StandardCharsets.UTF_8)));
        return this.managedSqlEngineSchedulerAdapter.prepare(tenant, dataWarehouse)
                // ADR 0100 §4: coordinator and workers count in runs.cpu.max / runs.memory.max.
                .then(Mono.defer(() -> admit(tenant, dataWarehouse)))
                .then(Mono.defer(() -> companionSecret(tenant, secret)))
                .flatMap(sealed -> {
                    dataWarehouse.setPassword(sealed.getId());
                    return this.managedSqlEngineSchedulerAdapter.create(tenant, dataWarehouse, rawPassword)
                            .flatMap(deployed -> this.dataWarehouseRepositoryAdapter.createDataWarehouse(tenant, dataWarehouse)
                                    .onErrorResume(e -> this.managedSqlEngineSchedulerAdapter.delete(tenant, dataWarehouse)
                                            .onErrorResume(cleanup -> {
                                                log.error("Warehouse {}: cluster objects not removed after the row failure", dataWarehouse.getId(), cleanup);
                                                return Mono.empty();
                                            })
                                            .then(Mono.<DataWarehouse>error(e))))
                            .onErrorResume(e -> Mono.defer(() -> SystemAuthentications.runAsSystem(
                                            this.secretManagerInputPort.deleteSecretById(tenant, sealed.getId()), tenant.getId(), this.issuerOrigin))
                                    .onErrorResume(cleanup -> {
                                        log.error("Warehouse {}: sealed secret not removed after the deployment failure", dataWarehouse.getId(), cleanup);
                                        return Mono.empty();
                                    })
                                    .then(Mono.<DataWarehouse>error(e)));
                })
                .flatMap(p -> this.quotaManagerInputPort.incrementOrDecrementValueForQuota(tenant, Quotas.DATAWAREHOUSES_MAX, 1).thenReturn(p))
                .flatMap(p -> this.searchOperationAdapter.save(tenant, p).thenReturn(p));
    }

    /**
     * The resource quotas of a managed warehouse (ADR 0100 §4); absent from the tests that build this manager by
     * hand.
     */
    private DataWarehouseQuotaGuard dataWarehouseQuotaGuard;

    @Autowired(required = false)
    void setDataWarehouseQuotaGuard(DataWarehouseQuotaGuard dataWarehouseQuotaGuard) {
        this.dataWarehouseQuotaGuard = dataWarehouseQuotaGuard;
    }

    private Mono<Void> admit(Tenant tenant, DataWarehouse dataWarehouse) {
        return this.dataWarehouseQuotaGuard == null ? Mono.empty() : this.dataWarehouseQuotaGuard.admit(tenant, dataWarehouse);
    }

    /**
     * Resume (ADR 0100 §4): a warehouse recorded as STOPPED goes through the quotas again, then is recorded as
     * running BEFORE startup (a failure leaves it counted rather than forgotten, like a workspace); a warehouse
     * already running is neither recounted nor refused — starting is idempotent.
     */
    private Mono<Void> admitIfStopped(Tenant tenant, DataWarehouse dataWarehouse) {
        // Its OWN, short transaction (review of #466): the tenant quota lock is held until the commit of
        // `stopped = false`, not during the cluster calls that follow.
        return inTransaction(this.dataWarehouseRepositoryAdapter.isDataWarehouseStopped(tenant, dataWarehouse.getId())
                .defaultIfEmpty(false)
                .flatMap(stopped -> stopped
                        ? admit(tenant, dataWarehouse).then(Mono.defer(() ->
                        this.dataWarehouseRepositoryAdapter.markDataWarehouseStopped(tenant, dataWarehouse.getId(), false)))
                        : Mono.<Void>empty()));
    }

    /**
     * TLS of a managed database created before it (lot 1): set at the next resume ({@code POST …/start}), which
     * restarts its pod; the certificate is kept in the row (graal-api pins it right away). A database that
     * already has it: nothing. Review of #466: the cluster calls (Secret, StatefulSet) are made OUTSIDE any
     * R2DBC transaction, then the row is written in a short transaction; two concurrent resumes receive the SAME
     * certificate (that of the Secret, never replaced as long as it is ours: {@code enableTls}), the row and the
     * Secret do not diverge.
     */
    private Mono<Void> ensureTls(Tenant tenant, DataWarehouse dataWarehouse) {
        if (isAdoptedCluster(dataWarehouse)) {
            // ADR 0119: Spilo carries its own TLS (self-signed), reached with sslmode=require.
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

    /** ADR 0140: the database kinds of the add-on modules; none in the tests that build this manager by hand. */
    private DatabaseKinds databaseKinds = DatabaseKinds.NONE;

    @Autowired(required = false)
    void setDatabaseKinds(DatabaseKinds databaseKinds) {
        this.databaseKinds = databaseKinds;
    }

    /**
     * A warehouse on a declared kind (ADR 0140): an external database only, of a kind that a module declares and
     * offers as a warehouse, with its driver, and fields the kind accepts. The port is written on the warehouse.
     */
    private Mono<Void> checkDeclaredKind(DataWarehouse dataWarehouse) {
        if (!(dataWarehouse.getOptions() instanceof ModuleOptions options)) {
            return Mono.empty();
        }
        return Mono.defer(() -> {
            if (!EXTERNAL.equals(dataWarehouse.getType())) {
                return Mono.error(StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException("a database of a module is external"));
            }
            DatabaseKinds.Declared kind = this.databaseKinds.find(options.getKind());
            if (kind == null) {
                return Mono.error(StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException(DatabaseKinds.unknown(options.getKind())));
            }
            if (!kind.uses().contains(DatabaseKind.Use.WAREHOUSE)) {
                return Mono.error(StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException("a " + kind.label() + " database is not offered as a warehouse"));
            }
            try {
                kind.checkDatabase(options.getDatabase(), options.getSchema());
                int port = options.getPort() == null ? kind.defaultPort(options.getSslMode()) : options.getPort();
                kind.encryption(options.getSslMode());
                options.setPort(port);
            } catch (IllegalArgumentException e) {
                return Mono.error(StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException(e.getMessage()));
            }
            String missing = this.dataWarehouseSqlAdapter.missingFeature(dataWarehouse);
            return missing == null ? Mono.empty() : Mono.error(new FeatureDisabledException(missing));
        });
    }

    /** The short transactions of the resume (review of #466); absent from the tests that build this manager by hand. */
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
     * The deployment of dedicated SQL engines (ADR 0100, lot 2); absent from the tests that build this manager by
     * hand.
     */
    private ManagedSqlEngineSchedulerAdapter managedSqlEngineSchedulerAdapter;

    @Autowired(required = false)
    void setManagedSqlEngineSchedulerAdapter(ManagedSqlEngineSchedulerAdapter managedSqlEngineSchedulerAdapter) {
        this.managedSqlEngineSchedulerAdapter = managedSqlEngineSchedulerAdapter;
    }

    /**
     * The secret of a warehouse password, created as SYSTEM (ADR 0096): the permission to create
     * the warehouse is enough, it does not additionally require {@code /secret/create} on the tenant. Label
     * {@code datawarehouse}; it is then opened as system ({@link #engineSecret}).
     */
    /**
     * Labels of the sealed secret of a managed database: the warehouse, and its project if it has one
     * (2026-11-06: without the project, this secret was the only one of a tenant to remain invisible from the
     * project).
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

        // The refusal was BUILT then thrown away (`Mono.error(...)` as a statement, without `return`): a PATCH
        // changed the type silently, and absent options came out as an NPE, hence a 500 (2026-10-03,
        // NoDiscardedErrorTest).
        if (newDataWarehouse.getOptions() == null) {
            return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("options"));
        }
        if (oldDataWarehouse.getOptions() != null && !oldDataWarehouse.getOptions().getClass().equals(newDataWarehouse.getOptions().getClass())) {
            return Mono.error(StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException("type can not be changed"));
        }
        // Nor `managed` ↔ `external` (security review of #439): a dedicated engine turned `external` would keep the
        // host set by the server, a platform schema turned `managed` would be read as a deployed engine.
        if (!Objects.equals(oldDataWarehouse.getType(), newDataWarehouse.getType())) {
            return Mono.error(StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException("type can not be changed"));
        }
        String sqlEngineChanged = sqlEngineChange(oldDataWarehouse, newDataWarehouse);
        if (sqlEngineChanged != null) {
            return Mono.error(StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException(sqlEngineChanged + " of a trino or starburst data warehouse can not be changed"));
        }
        if (!isManagedDatabase(oldDataWarehouse) && oldDataWarehouse.getOptions() instanceof ExternalDataWarehouseOptions before
                && newDataWarehouse.getOptions() instanceof ExternalDataWarehouseOptions after) {
            // An EXTERNAL warehouse has no certificate set by the server: a PATCH does not write one (read-only).
            after.setTlsCertificate(before.getTlsCertificate());
        }
        if (oldDataWarehouse.getOptions() instanceof ModuleOptions before && newDataWarehouse.getOptions() instanceof ModuleOptions after
                && !Objects.equals(before.getKind(), after.getKind())) {
            return Mono.error(StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException("kind can not be changed"));
        }
        if (oldDataWarehouse.getOptions() instanceof PostgreSQLOptions beforePg
                && newDataWarehouse.getOptions() instanceof PostgreSQLOptions afterPg) {
            // ADR 0119: `standby` is never read from a body (only promotion changes it), and neither the engine nor the
            // adoption changes through PATCH (a PATCH neither adopts nor "un-adopts" a warehouse).
            if (!Objects.equals(beforePg.getEngine(), afterPg.getEngine())
                    || !(beforePg.getAdopt() == null ? afterPg.getAdopt() == null : beforePg.getAdopt().sameSourceAs(afterPg.getAdopt()))) {
                return Mono.error(StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException(
                        "engine or adopt (client_namespaces and backup_secret apart) of a data warehouse can not be changed"));
            }
            afterPg.setStandby(beforePg.getStandby());
        }
        // The version is the one the server observes (creation, switchover of an upgrade): never read from a PATCH body.
        newDataWarehouse.setVersion(oldDataWarehouse.getVersion());
        if (isManagedDatabase(oldDataWarehouse)) {
            // The host of a managed database is the one the JDBC policy admits: it never changes after creation.
            String changed = managedDatabaseChange(oldDataWarehouse, newDataWarehouse);
            if (changed != null) {
                return Mono.error(StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException(changed + " of a managed data warehouse can not be changed"));
            }
        }
        return this.rbacService.doIfPermission(tenant, CommonActions.DATAWAREHOUSE, oldDataWarehouse.getId(), CommonActions.DATAWAREHOUSE_EDIT,
                DataResourceRights.doIfCanAttach(this.rbacService, tenant, newDataWarehouse.getLabels(), oldDataWarehouse.getLabels(), Mono.just(true))
                        .then(Objects.equals(oldDataWarehouse.getIdentityId(), newDataWarehouse.getIdentityId())
                                ? Mono.empty() : IdentityUse.check(this.rbacService, tenant, newDataWarehouse.getIdentityId()))
                        .then(UserLabels.verify(newDataWarehouse.getMetadata(), StandardErrorCodes.DATAWAREHOUSE_INVALID))
                        .then(checkDeclaredKind(newDataWarehouse))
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
     * ADR 0119 (2026-12-10): a PATCH of {@code options.adopt.client_namespaces} rewrites the NetworkPolicy of
     * the adopted cluster, BEFORE the row (a refusing cluster leaves the row as is, the replayed PATCH still
     * sees the difference).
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
     * ADR 0119 (2026-12-11): a PATCH of {@code options.adopt.backup_secret} sets the S3 backup identity in the
     * CR of the adopted cluster, BEFORE the row (same rule as {@code client_namespaces}).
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

    /** The first deployment field that a PATCH changes on a managed database, or {@code null}. */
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
     * ADR 0100, lot 2: on a {@code trino} or a {@code starburst}, the host, port and certificate are those the
     * server set (which is what makes a {@code trino} a dedicated engine); on a dedicated engine, neither is its
     * deployment. The first field a PATCH changes, or {@code null}.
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
        // ADR 0104: the infrastructure of a trino or starburst never changes through PATCH, in either direction — a
        // dedicated Trino that lost it would fall back to the platform's Trino, a platform schema that gained one
        // would call itself dedicated without any engine having been deployed.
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
     * {@code purge}: also removes the volumes of a managed database (otherwise they are kept, ADR 0100). The
     * cluster objects go BEFORE the row: a refusing cluster leaves the warehouse, which can be deleted again.
     */
    @Override
    public Mono<DataWarehouse> deleteDataWarehouseById(Tenant tenant, String id, boolean purge) {
        return this.rbacService.doIfPermission(tenant, CommonActions.DATAWAREHOUSE, id, CommonActions.DATAWAREHOUSE_DELETE,
                this.dataWarehouseRepositoryAdapter.findDataWarehouseById(tenant, id)
                        .flatMap(dataWarehouse -> migrationSecretIdOf(tenant, dataWarehouse).flatMap(migrationId -> deleteManagedDatabase(tenant, dataWarehouse, purge)
                                .then(Mono.defer(() -> deleteDedicatedSqlEngine(tenant, dataWarehouse)))
                                .then(Mono.defer(() -> this.dataWarehouseRepositoryAdapter.deleteDataWarehouse(tenant, dataWarehouse)))
                                // The held secret of the migration account, purge or not, AFTER the row (review of 2026-11-12): a
                                // remaining row never points to a vanished secret; without a row, nobody would open it anymore
                                // (a re-adopted volume receives a new account: the accounts container realigns it on ITS Secret).
                                .then(Mono.defer(() -> dropMigrationSecret(tenant, dataWarehouse, migrationId.orElse(null))))
                                .then(delete(tenant, dataWarehouse))
                                .then(this.searchOperationAdapter.delete(tenant, dataWarehouse))
                                .then(this.quotaManagerInputPort.incrementOrDecrementValueForQuota(tenant, Quotas.DATAWAREHOUSES_MAX, -1))
                                .then(createUsage(tenant, dataWarehouse))
                                .thenReturn(dataWarehouse)
                        )))
                // Debt 17: the assignments carried by the resource go with it.
                .flatMap(deleted -> this.rbacService.forgetResource(tenant, CommonActions.DATAWAREHOUSE, deleted.getId()).thenReturn(deleted))
                // ADR 0108: its platform connection and the secret of the latter too.
                .flatMap(deleted -> ManagedConnectionHooks.forget(this.managedConnections, tenant, ManagedResource.DATAWAREHOUSE, deleted.getId()).thenReturn(deleted));
    }

    /**
     * The platform connection of each managed warehouse (ADR 0108); absent from the tests that build this manager
     * by hand.
     */
    private org.springframework.beans.factory.ObjectProvider<graal.systems.system.port.ManagedConnectionsInputPort> managedConnections;

    @Autowired(required = false)
    void setManagedConnections(org.springframework.beans.factory.ObjectProvider<graal.systems.system.port.ManagedConnectionsInputPort> managedConnections) {
        this.managedConnections = managedConnections;
    }

    /**
     * No enclosing transaction (review of #466): the resume checks the quotas under the tenant lock in a
     * SHORT transaction ({@link #admitIfStopped}), TLS of a lot 1 database writes its row in its own
     * ({@link #ensureTls}), and the cluster calls (Secret, rollout, scaling) are made outside any
     * transaction — an R2DBC connection never waits for the apiserver.
     */
    @Override
    public Mono<DataWarehouse> startDataWarehouse(Tenant tenant, String id) {
        return onManagedDatabase(tenant, id, true);
    }

    @Override
    public Mono<DataWarehouse> stopDataWarehouse(Tenant tenant, String id) {
        return onManagedDatabase(tenant, id, false);
    }

    /** The feature named by the 501 of the rotation of a running engine when it is switched off by configuration. */
    public static final String ENGINE_ROTATION_FEATURE = "datawarehouse.engine-rotation";

    /**
     * ADR 0113, follow-up 3: {@code POST /datawarehouses/{id}/rotate} (true by default; false = 501
     * {@value #ENGINE_ROTATION_FEATURE}).
     */
    @Setter
    @Value("${graal.datawarehouse.managed.engine-rotation.enabled:true}")
    private boolean engineRotationEnabled = true;

    /**
     * ADR 0113, follow-up 3: the secrets of a RUNNING dedicated Trino (engine Polaris secret,
     * {@code graal_writer} and {@code graal_reader} accounts) rotate — generation raised, Secret rewritten,
     * coordinator and workers restarted. Order: feature switched off (501), permission
     * {@code /datawarehouse/edit} (403), warehouse (404), then 400 {@code DATAWAREHOUSE_INVALID} if it is not a
     * dedicated Trino or if it is not {@code running} (a stopped engine rotates at its {@code start}); 409
     * {@code DATAWAREHOUSE_ROTATION_IN_PROGRESS} if it is {@code starting} (rotation or restart in progress) or
     * if a concurrent rotation wins.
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
                                            // A restart in progress (a rotation just accepted, a resume): 409, to be replayed.
                                            ? Mono.<DataWarehouse>error(StandardErrorCodes.DATAWAREHOUSE_ROTATION_IN_PROGRESS.conflict(id))
                                            : !"running".equals(status)
                                            ? Mono.<DataWarehouse>error(StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException(
                                            "only a running engine can be rotated (it is " + status + "); a stopped engine is rotated by POST /datawarehouses/{id}/start"))
                                            : this.managedSqlEngineSchedulerAdapter.rotate(tenant, dataWarehouse, readOnlyPassword(tenant, dataWarehouse))
                                            .thenReturn(dataWarehouse));
                        }));
    }

    /**
     * The password of the read-only account of a dedicated engine, opened under the system identity ONLY if the
     * adapter subscribes to it (rewriting {@code password.db} at a rotation); empty without a sealed secret.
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
                                        // Recorded AFTER the successful stop: the warehouse only leaves the quotas once stopped.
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
                                    // TLS first (cluster outside the transaction, then the row), quotas next (short
                                    // transaction), scaling last: a refused quota leaves a database stopped but on TLS.
                                    ? ensureTls(tenant, dataWarehouse)
                                    // The migration account of a database created before it (addendum of 2026-11-12), same rule.
                                    .then(Mono.defer(() -> ensureMigrationAccount(tenant, dataWarehouse)))
                                    .then(Mono.defer(() -> admitIfStopped(tenant, dataWarehouse)))
                                    .then(Mono.defer(() -> this.managedDatabaseSchedulerAdapter.start(tenant, dataWarehouse)))
                                    : this.managedDatabaseSchedulerAdapter.stop(tenant, dataWarehouse)
                                    .then(Mono.defer(() -> this.dataWarehouseRepositoryAdapter.markDataWarehouseStopped(tenant, dataWarehouse.getId(), true))))
                                    .thenReturn(dataWarehouse);
                        }));
    }

    /**
     * A dedicated SQL engine: its objects go, then the sealed secret (no volume keeps data to reopen with
     * this password). An unreachable vault does not leave the warehouse half-deleted: the failure is logged.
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
                    log.error("Warehouse {}: sealed secret {} not removed after the deletion", dataWarehouse.getId(), sealedId, e);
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
        // The held secret of the migration account goes AFTER the row (deleteDataWarehouseById), purge or not.
        Mono<Void> cluster = this.managedDatabaseSchedulerAdapter.delete(tenant, dataWarehouse, purge);
        if (!purge) {
            // Without purge, the volume stays (Retain) and the Kubernetes Secret goes with the StatefulSet: the password
            // sealed in the vault (that of the READ-ONLY account) is then the ONLY copy of the one that opens this volume
            // (engines keep the accounts of already initialized data). So it is kept, tagged `datawarehouse=<id>`.
            // Debt: the superuser password exists only in the Kubernetes Secret, which goes with the StatefulSet.
            return cluster;
        }
        // Purge: the volume goes too, nothing opens with this password anymore. An unreachable vault must not
        // leave the warehouse half-deleted: the row goes, the failure is logged with the secret's id.
        String sealedId = dataWarehouse.getPassword();
        if (StringUtils.isBlank(sealedId)) {
            return cluster;
        }
        return cluster.then(Mono.defer(() -> SystemAuthentications.runAsSystem(
                        this.secretManagerInputPort.deleteSecretById(tenant, sealedId), tenant.getId(), this.issuerOrigin)
                .onErrorResume(e -> {
                    log.error("Warehouse {}: sealed secret {} not removed after the purge", dataWarehouse.getId(), sealedId, e);
                    return Mono.empty();
                }))).then();
    }

    /**
     * Only Starburst (legacy, under license) has a deployment to delete. The schema of a {@code trino}
     * warehouse is KEPT: its tables are the tenant's data, not a resource of the
     * warehouse — deleting them takes an explicit gesture (DROP), not a side effect.
     */
    private Mono<Void> delete(Tenant tenant, DataWarehouse dataWarehouse) {
        if (MANAGED.equals(dataWarehouse.getType()) && isStarburst(dataWarehouse) && !isDedicatedSqlEngine(dataWarehouse)) {
            return this.dataWarehouseSchedulerAdapter.delete(tenant, dataWarehouse);
        } else {
            return Mono.just(dataWarehouse).then();
        }
    }

    /** The LAST period of the managed warehouse, on its deletion (2026-10-26): see {@link UsagePeriods}. */
    private Mono<Void> createUsage(Tenant tenant, DataWarehouse dataWarehouse) {
        // The platform's Trino has no dedicated instance: nothing to bill on deletion.
        if (!(MANAGED.equals(dataWarehouse.getType()) && (isStarburst(dataWarehouse) || isDedicatedSqlEngine(dataWarehouse)))) {
            return Mono.empty();
        }
        return UsagePeriods.close(this.usagePeriodRepositoryAdapter, this.usageRepositoryAdapter, tenant,
                UsagePeriods.dataWarehouse(dataWarehouse), this.instantFactory.now());
    }

    /** How far each resource has been billed (2026-10-26); absent from the tests that build this manager by hand. */
    private graal.systems.system.adapter.UsagePeriodRepositoryAdapter usagePeriodRepositoryAdapter;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setUsagePeriodRepositoryAdapter(graal.systems.system.adapter.UsagePeriodRepositoryAdapter usagePeriodRepositoryAdapter) {
        this.usagePeriodRepositoryAdapter = usagePeriodRepositoryAdapter;
    }

    public static Map<String, Integer> getInstanceTypesForManagedDataWarehouse(DataWarehouse dataWarehouse) {
        Map<String, Integer> list = new HashMap<>();
        ManagedDataWarehouseOptions options = (ManagedDataWarehouseOptions) dataWarehouse.getOptions();
        // S0: pattern switch (JDK 17 preview) rewritten as instanceof, identical behavior.
        if (options instanceof TrinoOptions o) {
            list.compute(o.getWorkerInstanceType(), (k, n) -> zeroIfNull(n) + zeroIfNull(o.getNumberWorkers()));
            list.compute(o.getCoordinatorInstanceType(), (k, n) -> zeroIfNull(n) + 1);
        } else if (options instanceof StarburstOptions o) {
            list.compute(o.getWorkerInstanceType(), (k, n) -> zeroIfNull(n) + zeroIfNull(o.getNumberWorkers()));
            list.compute(o.getCoordinatorInstanceType(), (k, n) -> zeroIfNull(n) + 1);
            list.compute(o.getDatabaseInstanceType(), (k, n) -> zeroIfNull(n) + 1);
        }
        // ADR 0100, lot 2: a dedicated engine no longer has a metadata database (missing type),
        // and zero workers is allowed.
        list.remove(null);
        list.values().removeIf(n -> n == null || n <= 0);
        return list;
    }

    private static int zeroIfNull(Integer n) {
        return n == null ? 0 : n.intValue();
    }
}

