package graal.systems.meta.domain;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Database;
import graal.systems.core.FeatureDisabledException;
import graal.systems.core.Field;
import graal.systems.core.Layer;
import graal.systems.core.Metadata;
import graal.systems.core.NothingWrittenException;
import graal.systems.core.Table;
import graal.systems.core.Tenant;
import graal.systems.core.catalog.EngineColumn;
import graal.systems.core.catalog.EngineTable;
import graal.systems.core.catalog.TableEngine;
import graal.systems.core.date.InstantFactory;
import graal.systems.meta.CatalogSynchronization;
import graal.systems.meta.StandardErrorCodes;
import graal.systems.meta.adapter.CatalogSyncRepositoryAdapter;
import graal.systems.meta.adapter.DatabaseRepositoryAdapter;
import graal.systems.meta.adapter.FieldRepositoryAdapter;
import graal.systems.meta.adapter.LayerRepositoryAdapter;
import graal.systems.meta.adapter.TableRepositoryAdapter;
import graal.systems.meta.adapter.TechnicalCatalogAdapter;
import graal.systems.meta.port.CatalogSyncInputPort;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.ReactiveTransactionManager;
import org.springframework.transaction.reactive.TransactionalOperator;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.util.retry.Retry;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

/**
 * The synchronization of the governance catalog with the TECHNICAL catalog (2026-10-19). Before: Iceberg
 * tables only entered the catalog at the end of a run WITH artifacts, and a deleted table remained
 * displayed.
 *
 * <h2>What one pass does</h2>
 * <ol>
 *   <li>the COMPLETE list of the tables of the tenant's namespace ({@code t_<tenant>}), bounded to
 *       {@value #MAX_TABLES};</li>
 *   <li>the {@value #LAYER} layer and the namespace database, created if there is something to put there;</li>
 *   <li>first, the renames: a table is recognized by its Iceberg UUID, a column by its field id, and
 *       keeps its row, hence its governance. A name the catalog knows keeps its row; a row whose name is
 *       taken again soon after takes it back; a classification is never lost ({@link CatalogRenames});</li>
 *   <li>each table created or updated — TECHNICAL columns only: the description, the
 *       owner, the tags, the glossary and the certification are never rewritten; a table whose
 *       metadata file has not changed is not touched;</li>
 *   <li>each column added, retyped (normalized Iceberg type and Trino type), or marked
 *       {@code dropped} if it has disappeared from the schema;</li>
 *   <li>the catalog tables absent from the list: {@code dropped}, never deleted (their
 *       governance remains; a table recreated under the same name becomes {@code active} again). Nothing is
 *       marked if the list was truncated or failed.</li>
 * </ol>
 *
 * <p>A table is written in one transaction (name, technical columns, columns, classifications): a reader
 * never sees a new name without what protects it, and a failure leaves the row as it was. Tables that
 * pass data to one another in a rename share that transaction.</p>
 *
 * <h2>Several replicas</h2>
 * <p>One LEASE per tenant and per layer ({@code s_meta.catalog_sync}, taken by an atomic write):
 * a single replica synchronizes a tenant at a time. A request that arrives during a pass is noted,
 * and the holder replays the pass (at most {@value #MAX_REPLAYS} times): the table a run has just written
 * does not wait for the next period. The periodic pass runs only on the LEADER replica
 * ({@link CatalogSyncScheduler}). An event on one table takes no lease: the one who writes a row second
 * starts again from what the first one wrote, a pass included.</p>
 *
 * <h2>The triggers</h2>
 * <p>The request ({@code POST /layers/iceberg/synchronization}), the period, the end of ANY run (no longer
 * only of those that carry artifacts), and — planned — the events of a REST catalog through
 * {@link #onTableChanged}.</p>
 */
@Slf4j
@Service
public class CatalogSyncManager implements CatalogSyncInputPort {

    public static final String LAYER = "iceberg";
    /**
     * The layer of the published Hive metastores (ADR 0106, lot H2b): one database per (connection, Hive database),
     * named {@code <base>__<first 8 characters of the connection>}. Same lease, same rules as {@value #LAYER}.
     */
    public static final String HIVE_LAYER = "hive";
    static final int MAX_TABLES = 5000;
    static final int MAX_REPLAYS = 2;
    static final int MAX_COLUMN_NAME = 100;
    static final Duration LEASE = Duration.ofMinutes(15);
    /** How long a name a row was renamed from takes that row back: longer than any replacement by rename. */
    static final Duration NAME_RETURN = Duration.ofHours(24);
    static final String REPLICA = java.util.Optional.ofNullable(System.getenv("HOSTNAME")).filter(h -> !h.isBlank()).orElse("local");

    private final ObjectProvider<TechnicalCatalogAdapter> technical;
    private final LayerRepositoryAdapter layers;
    private final DatabaseRepositoryAdapter databases;
    private final TableRepositoryAdapter tables;
    private final FieldRepositoryAdapter fields;
    private final CatalogSyncRepositoryAdapter state;
    private final RbacService rbacService;
    private final InstantFactory instantFactory;
    /** The bound of the list ({@value #MAX_TABLES}); lowered by tests only. */
    int maxTables = MAX_TABLES;
    private ObjectProvider<graal.systems.meta.adapter.ExternalCatalogAdapter> external;

    /** The published external catalogs (bridge to {@code system}); absent, the {@value #HIVE_LAYER} layer stays empty. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setExternal(ObjectProvider<graal.systems.meta.adapter.ExternalCatalogAdapter> external) {
        this.external = external;
    }

    private ReactiveTransactionManager transactionManager;

    /** The database's; without one (unit tests), each write commits on its own. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setTransactionManager(ReactiveTransactionManager transactionManager) {
        this.transactionManager = transactionManager;
    }

    private Mono<Void> inTransaction(Mono<Void> work) {
        return this.transactionManager == null ? work : TransactionalOperator.create(this.transactionManager).transactional(work);
    }

    graal.systems.meta.adapter.ExternalCatalogAdapter external() {
        return this.external == null ? graal.systems.meta.adapter.ExternalCatalogAdapter.NONE
                : this.external.getIfAvailable(() -> graal.systems.meta.adapter.ExternalCatalogAdapter.NONE);
    }

    /** What a source writes into a table: its type, its description, the catalog of its engine. */
    record Kind(String type, String description, String engineCatalog) {
    }

    private Kind iceberg() {
        return new Kind("iceberg", "Table Iceberg", technical().engineCatalog());
    }

    private static boolean synchronizedLayer(String technicalName) {
        return LAYER.equals(technicalName) || HIVE_LAYER.equals(technicalName);
    }

    public CatalogSyncManager(ObjectProvider<TechnicalCatalogAdapter> technical, LayerRepositoryAdapter layers, DatabaseRepositoryAdapter databases,
                              TableRepositoryAdapter tables, FieldRepositoryAdapter fields, CatalogSyncRepositoryAdapter state,
                              RbacService rbacService, InstantFactory instantFactory) {
        this.technical = technical;
        this.layers = layers;
        this.databases = databases;
        this.tables = tables;
        this.fields = fields;
        this.state = state;
        this.rbacService = rbacService;
        this.instantFactory = instantFactory;
    }

    TechnicalCatalogAdapter technical() {
        return this.technical.getIfAvailable(() -> TechnicalCatalogAdapter.NONE);
    }

    // --- on demand -------------------------------------------------------------------------------

    /**
     * The permission first, then "is this a synchronized layer": a layer that exists is checked on
     * itself; the {@value #LAYER} layer not yet created, on the tenant.
     */
    private Mono<Void> guard(Tenant tenant, String layerName, String permission) {
        return this.layers.findLayerByIdOrName(tenant, layerName)
                .map(java.util.Optional::of)
                .defaultIfEmpty(java.util.Optional.empty())
                .flatMap(found -> {
                    if (found.isPresent()) {
                        Layer layer = found.get();
                        return this.rbacService.doIfPermission(tenant, CommonActions.CATALOG, layer.getId(), permission, Mono.just(layer))
                                .flatMap(l -> synchronizedLayer(l.getTechnicalName()) ? Mono.<Void>empty()
                                        : Mono.error(StandardErrorCodes.LAYER_NOT_SYNCHRONIZED.wrapAsException(layerName)));
                    }
                    if (!synchronizedLayer(layerName)) {
                        return Mono.error(new NothingWrittenException(StandardErrorCodes.LAYER_NOT_FOUND.getError(layerName)));
                    }
                    return this.rbacService.doIfPermission(tenant, CommonActions.CATALOG, tenant.getId(), permission, Mono.just(true)).then();
                });
    }

    @Override
    public Mono<CatalogSynchronization> synchronize(Tenant tenant, String layer) {
        return guard(tenant, layer, CommonActions.CATALOG_EDIT)
                .then(Mono.defer(() -> isHive(tenant, layer)))
                .flatMap(hive -> hive ? reconcileExternal(tenant, CatalogSynchronization.MANUAL) : Mono.defer(() -> technical().enabled()
                        ? reconcile(tenant, CatalogSynchronization.MANUAL)
                        : Mono.error(new FeatureDisabledException("iceberg"))));
    }

    /** Is the requested layer (by id or name) that of the Hive metastores? */
    private Mono<Boolean> isHive(Tenant tenant, String layer) {
        return this.layers.findLayerByIdOrName(tenant, layer).map(l -> HIVE_LAYER.equals(l.getTechnicalName()))
                .defaultIfEmpty(HIVE_LAYER.equals(layer));
    }

    @Override
    public Mono<CatalogSynchronization> lastSynchronization(Tenant tenant, String layer) {
        return guard(tenant, layer, CommonActions.CATALOG_READ)
                .then(Mono.defer(() -> isHive(tenant, layer)))
                .flatMap(hive -> hive
                        ? this.state.last(tenant, HIVE_LAYER).map(CatalogSyncManager::withoutDetail)
                        .defaultIfEmpty(CatalogSynchronization.of(HIVE_LAYER, CatalogSynchronization.NEVER, null))
                        : technical().enabled()
                        ? this.state.last(tenant, LAYER).map(CatalogSyncManager::withoutDetail)
                        .defaultIfEmpty(CatalogSynchronization.of(LAYER, CatalogSynchronization.NEVER, null))
                        : Mono.just(CatalogSynchronization.of(LAYER, CatalogSynchronization.DISABLED, null)));
    }

    /**
     * The report as it goes out: the error of a failed pass is the generic code, never an exception
     * message (security review of 2026-10-20). Also covers reports written BEFORE the fix,
     * which carried {@code e.getMessage()} (S3 path, JDBC host, class name…).
     */
    static CatalogSynchronization withoutDetail(CatalogSynchronization report) {
        if (report.error() == null || SYNCHRONIZATION_FAILED.equals(report.error())) {
            return report;
        }
        return new CatalogSynchronization(report.layer(), report.status(), report.trigger(), report.started(), report.finished(),
                report.tablesSeen(), report.tablesCreated(), report.tablesUpdated(), report.tablesUnchanged(), report.tablesDropped(),
                report.fieldsDropped(), report.truncated(), SYNCHRONIZATION_FAILED);
    }

    static final String SYNCHRONIZATION_FAILED = StandardErrorCodes.SYNCHRONIZATION_FAILED.getCode();

    // --- the platform --------------------------------------------------------------------------------

    @Override
    public void requestReconcile(Tenant tenant, String trigger) {
        if (!technical().enabled()) {
            return;
        }
        reconcile(tenant, trigger)
                .subscribeOn(Schedulers.boundedElastic())
                .subscribe(r -> log.debug("catalog {}: synchronization {} ({})", tenant.getId(), r.status(), trigger),
                        e -> log.error("catalog {}: synchronization failed ({})", tenant.getId(), trigger, e));
    }

    @Override
    public Mono<CatalogSynchronization> reconcile(Tenant tenant, String trigger) {
        if (!technical().enabled()) {
            return Mono.just(CatalogSynchronization.of(LAYER, CatalogSynchronization.DISABLED, trigger));
        }
        return reconcile(tenant, trigger, 0);
    }

    @Override
    public Mono<CatalogSynchronization> reconcileExternal(Tenant tenant, String trigger) {
        return reconcile(tenant, trigger, 0, HIVE_LAYER);
    }

    private Mono<CatalogSynchronization> reconcile(Tenant tenant, String trigger, int replay) {
        return reconcile(tenant, trigger, replay, LAYER);
    }

    private Mono<CatalogSynchronization> reconcile(Tenant tenant, String trigger, int replay, String layerName) {
        String owner = REPLICA + ":" + UUID.randomUUID();
        return this.state.tryLease(tenant, layerName, owner, trigger, LEASE).flatMap(leased -> {
            if (!leased) {
                return this.state.request(tenant, layerName).thenReturn(CatalogSynchronization.of(layerName, CatalogSynchronization.QUEUED, trigger));
            }
            Instant started = this.instantFactory.now();
            return (HIVE_LAYER.equals(layerName) ? roundExternal(tenant, trigger, started) : round(tenant, trigger, started))
                    .onErrorResume(e -> {
                        if (overtaken(e)) {
                            log.info("catalog {}: a table was carried over by its reader during the pass, which starts again", tenant.getId());
                            return this.state.request(tenant, layerName).thenReturn(failed(layerName, trigger, started));
                        }
                        // The detail stays on the server (log); the report, readable by any catalog reader and
                        // kept in the database, carries only the generic code (security review of 2026-10-20).
                        log.error("catalog {}: synchronization with the technical catalog failed ({}, triggered by {}, started at {})",
                                tenant.getId(), SYNCHRONIZATION_FAILED, trigger, started, e);
                        return Mono.just(failed(layerName, trigger, started));
                    })
                    .flatMap(report -> this.state.release(tenant, layerName, owner, report)
                            .flatMap(again -> again && replay < MAX_REPLAYS
                                    ? reconcile(tenant, trigger, replay + 1, layerName)
                                    : Mono.just(report)))
                    // Whoever asked for the pass left (a closed page): the next one does not wait for the lease to end.
                    .doOnCancel(() -> this.state.release(tenant, layerName, owner, failed(layerName, trigger, started))
                            .subscribe(again -> log.info("catalog {}: synchronization given up, its caller left ({})", tenant.getId(), trigger),
                                    e -> log.warn("catalog {}: the lease of a synchronization given up stays until it ends", tenant.getId(), e)));
        });
    }

    private CatalogSynchronization failed(String layerName, String trigger, Instant started) {
        return new CatalogSynchronization(layerName, CatalogSynchronization.FAILED, trigger, started, this.instantFactory.now(),
                0, 0, 0, 0, 0, 0, false, SYNCHRONIZATION_FAILED);
    }

    /** Somebody else wrote the same rows in the meantime: what was read before writing is no longer true. */
    private static boolean overtaken(Throwable e) {
        return e instanceof DuplicateKeyException || e instanceof ConcurrencyFailureException;
    }

    /** The counters of a pass. */
    static final class Counts {
        final AtomicInteger created = new AtomicInteger();
        final AtomicInteger updated = new AtomicInteger();
        final AtomicInteger unchanged = new AtomicInteger();
        final AtomicInteger dropped = new AtomicInteger();
        final AtomicInteger fieldsDropped = new AtomicInteger();
    }

    private Mono<CatalogSynchronization> round(Tenant tenant, String trigger, Instant started) {
        TechnicalCatalogAdapter tech = technical();
        String namespace = tech.namespace(tenant);
        Counts counts = new Counts();
        int max = this.maxTables;
        return tech.listTables(tenant, max + 1).collectList().flatMap(listed -> {
            boolean truncated = listed.size() > max;
            List<EngineTable> engineTables = truncated ? listed.subList(0, max) : listed;
            if (truncated) {
                log.warn("catalog {}: more than {} tables in {} — nothing will be marked dropped this round", tenant.getId(), max, namespace);
            }
            return this.layers.findLayerByIdOrName(tenant, LAYER)
                    .map(java.util.Optional::of)
                    .defaultIfEmpty(java.util.Optional.empty())
                    .flatMap(existing -> {
                        if (existing.isEmpty() && engineTables.isEmpty()) {
                            // nothing in the engine, nothing in the catalog: we do not create an empty layer per tenant
                            return Mono.just(report(trigger, started, 0, counts, truncated));
                        }
                        return layer(tenant, existing.orElse(null))
                                .flatMap(layer -> database(tenant, layer, namespace)
                                        .flatMap(database -> this.tables.findTables(tenant, layer, database)
                                                .collectMap(Table::getTechnicalName)
                                                .flatMap(before -> write(tenant, layer, database, before, engineTables, truncated,
                                                        counts, iceberg())
                                                        .flatMap(known -> truncated ? Mono.empty()
                                                                : dropMissing(tenant, database, known, engineTables, counts)))))
                                // the report is built AFTER the pass (thenReturn would evaluate it at assembly, counters at 0)
                                .then(Mono.fromSupplier(() -> report(trigger, started, engineTables.size(), counts, truncated)));
                    });
        });
    }

    private CatalogSynchronization report(String trigger, Instant started, int seen, Counts c, boolean truncated) {
        return report(LAYER, trigger, started, seen, c, truncated);
    }

    private CatalogSynchronization report(String layer, String trigger, Instant started, int seen, Counts c, boolean truncated) {
        return new CatalogSynchronization(layer, CatalogSynchronization.COMPLETED, trigger, started, this.instantFactory.now(), seen,
                c.created.get(), c.updated.get(), c.unchanged.get(), c.dropped.get(), c.fieldsDropped.get(), truncated, null);
    }

    private Mono<Layer> layer(Tenant tenant, Layer existing) {
        return layer(tenant, existing, LAYER, "Tables of the platform's Iceberg catalog, synchronized by graal");
    }

    private Mono<Layer> layer(Tenant tenant, Layer existing, String name, String description) {
        if (existing != null) {
            return Mono.just(existing);
        }
        Instant now = this.instantFactory.now();
        Layer layer = new Layer();
        layer.setId(UUID.randomUUID().toString());
        layer.setName(name);
        layer.setTechnicalName(name);
        layer.setDescription(description);
        layer.setCreated(now);
        layer.setUpdated(now);
        // Created by the platform: no Catalog Owner (nobody to assign it to); permissions come from the
        // tenant (Catalog Reader / Contributor / Owner), as for any layer.
        return this.layers.createLayer(tenant, layer)
                // two replicas with no common lease (event + pass): the other one created it in the meantime
                .onErrorResume(e -> this.layers.findLayerByIdOrName(tenant, name));
    }

    private Mono<Database> database(Tenant tenant, Layer layer, String namespace) {
        return database(tenant, layer, namespace, namespace, "Iceberg namespace of the tenant (Trino schema)");
    }

    private Mono<Database> database(Tenant tenant, Layer layer, String namespace, String displayName, String description) {
        return this.databases.findDatabaseByIdOrName(tenant, layer, namespace)
                .switchIfEmpty(Mono.defer(() -> {
                    Instant now = this.instantFactory.now();
                    Database database = new Database();
                    database.setId(UUID.randomUUID().toString());
                    database.setName(displayName);
                    database.setTechnicalName(namespace);
                    database.setDescription(description);
                    database.setCreated(now);
                    database.setUpdated(now);
                    return this.databases.createDatabase(tenant, layer, database)
                            .onErrorResume(e -> this.databases.findDatabaseByIdOrName(tenant, layer, namespace));
                }));
    }

    // --- renames ----------------------------------------------------------------------------------

    /** The classification the column of a field id had before the pass wrote anything. */
    private record Former(String fieldId, String classification) {
    }

    /**
     * The engine tables of a database carried over: first the renames, then what each written table must
     * keep of the classifications (read before any write), then the writes. Returns the catalog tables by
     * their names after the renames.
     *
     * @param partial {@code listed} is not the whole database: a name that is not in it may still exist
     */
    private Mono<Map<String, Table>> write(Tenant tenant, Layer layer, Database database, Map<String, Table> before,
                                           List<EngineTable> listed, boolean partial, Counts counts, Kind kind) {
        return (partial ? stillThere(tenant, database, before, listed) : Mono.just(List.<EngineTable>of())).flatMap(there -> {
            List<EngineTable> present = Stream.concat(listed.stream(), there.stream()).toList();
            // An unreadable table is present, but there is nothing to write from it.
            List<EngineTable> written = Stream.concat(listed.stream(), there.stream().filter(t -> t.metadataLocation() != null)).toList();
            Followed followed = follow(tenant, database, before, present);
            Map<String, Table> known = followed.known();
            Map<String, List<Table>> carriers = new HashMap<>();
            written.stream().filter(et -> et.uuid() != null && !upToDate(known.get(et.name()), et))
                    .forEach(et -> carriers.put(et.name(), carriers(before.values(), known.get(et.name()), et.uuid())));
            return Flux.fromIterable(carriers.entrySet())
                    .concatMap(c -> formerClassifications(tenant, layer, database, c.getValue())
                            .map(former -> Map.entry(c.getKey(), former)))
                    .collectMap(Map.Entry::getKey, Map.Entry::getValue)
                    .flatMap(former -> Flux.fromIterable(together(written, carriers, followed.moves()))
                            .concatMap(group -> writeTogether(tenant, layer, database, known, group, followed.renames(), former,
                                    counts, kind))
                            .then(Mono.just(known)));
        });
    }

    /**
     * The entries in the groups that must commit together: a table that takes its classifications from the
     * row of another entry, or its name from a row that leaves it. Mostly groups of one.
     */
    private static Collection<List<EngineTable>> together(List<EngineTable> written, Map<String, List<Table>> carriers,
                                                          Map<String, String> moves) {
        Map<String, List<EngineTable>> groups = new LinkedHashMap<>();
        written.forEach(et -> groups.put(et.name(), new ArrayList<>(List.of(et))));
        carriers.forEach((name, rows) -> rows.forEach(row -> merge(groups, name, row.getTechnicalName())));
        moves.forEach((old, next) -> merge(groups, next, old));
        // one list per group, however many names lead to it
        return groups.values().stream().distinct().toList();
    }

    private static void merge(Map<String, List<EngineTable>> groups, String one, String other) {
        List<EngineTable> into = groups.get(one);
        List<EngineTable> from = groups.get(other);
        if (into == null || from == null || into == from) {
            return;
        }
        into.addAll(from);
        // by identity: every name of the absorbed group now leads to the same list
        groups.replaceAll((name, group) -> group == from ? into : group);
    }

    /**
     * One transaction: the renames first, which free the names, then the tables. A failure fails the pass,
     * whose report then carries no count: what was counted inside a rolled back transaction shows nowhere.
     */
    private Mono<Void> writeTogether(Tenant tenant, Layer layer, Database database, Map<String, Table> known,
                                     List<EngineTable> group, Map<String, Mono<Void>> renames,
                                     Map<String, Map<Integer, Former>> former, Counts counts, Kind kind) {
        return Mono.defer(() -> {
            List<Mono<Void>> writes = new ArrayList<>();
            group.stream().map(et -> renames.get(et.name())).filter(Objects::nonNull).forEach(writes::add);
            group.forEach(et -> upsert(tenant, layer, database, known.get(et.name()), et,
                    former.getOrDefault(et.name(), Map.of()), counts, kind).ifPresent(writes::add));
            return writes.isEmpty() ? Mono.empty() : inTransaction(Flux.concat(writes).then());
        });
    }

    private static boolean upToDate(Table row, EngineTable et) {
        return row != null && et.uuid().equals(row.getEngineUuid()) && et.metadataLocation() != null
                && et.metadataLocation().equals(row.getEngineMetadataLocation());
    }

    /** The catalog tables after the renames (old name → new name), and the write of each, by new name. */
    private record Followed(Map<String, Table> known, Map<String, String> moves, Map<String, Mono<Void>> renames) {
    }

    /** Applies the renames to the rows in memory; each is written with its table. */
    private Followed follow(Tenant tenant, Database database, Map<String, Table> known, List<EngineTable> present) {
        Instant now = this.instantFactory.now();
        CatalogRenames.Moves moves = CatalogRenames.moves(known, Table::getEngineUuid, t -> !"dropped".equals(t.getStatus()),
                Table::getEngineFormerName, Table::getEngineRenamedAt, now.minus(NAME_RETURN), present, EngineTable::name, EngineTable::uuid);
        Map<String, String> all = moves.all();
        Map<String, Table> after = new LinkedHashMap<>(known);
        after.keySet().removeAll(all.keySet());
        Map<String, Mono<Void>> renames = new HashMap<>();
        all.forEach((old, next) -> {
            log.info("catalog {}: table {} renamed to {}, its governance follows", tenant.getId(), old, next);
            Table table = known.get(old);
            String former = moves.returned().containsKey(old) ? null : old;
            renames.put(next, this.tables.renameTechnical(tenant, database, table, next, former, now));
            table.setName(Objects.equals(table.getName(), table.getTechnicalName()) ? next : table.getName());
            table.setTechnicalName(next);
            table.setEngineFormerName(former);
            table.setEngineRenamedAt(now);
            after.put(next, table);
        });
        return new Followed(after, all, renames);
    }

    /** The tables that look renamed and whose present name, not in the partial list, is still in the engine. */
    private Mono<List<EngineTable>> stillThere(Tenant tenant, Database database, Map<String, Table> known, List<EngineTable> listed) {
        Set<String> names = new HashSet<>();
        Set<String> unknown = new HashSet<>();
        Set<String> uuids = new HashSet<>();
        listed.forEach(t -> {
            names.add(t.name());
            if (!known.containsKey(t.name())) {
                unknown.add(t.name());
                if (t.uuid() != null) {
                    uuids.add(t.uuid());
                }
            }
        });
        return Flux.fromIterable(known.values())
                .filter(t -> !names.contains(t.getTechnicalName())
                        && (t.getEngineUuid() != null && uuids.contains(t.getEngineUuid())
                        || t.getEngineFormerName() != null && unknown.contains(t.getEngineFormerName())))
                // unreadable is not gone: it stays in the list, with no identity
                .concatMap(t -> technical().loadTable(tenant, database.getTechnicalName(), t.getTechnicalName())
                        .onErrorResume(e -> Mono.just(new EngineTable(database.getTechnicalName(), t.getTechnicalName(), null, null, null,
                                null, null, null, Map.of()))))
                .collectList();
    }

    /** The rows that carried this UUID when the pass started; only the one about to be written, if it did. */
    private static List<Table> carriers(Collection<Table> rows, Table target, String uuid) {
        return target != null && uuid.equals(target.getEngineUuid()) ? List.of(target)
                : rows.stream().filter(t -> uuid.equals(t.getEngineUuid())).toList();
    }

    /** What the columns of a table about to be written must not lose: by field id, the classification held by its carriers. */
    private Mono<Map<Integer, Former>> formerClassifications(Tenant tenant, Layer layer, Database database, List<Table> carriers) {
        return Flux.fromIterable(carriers)
                .concatMap(t -> this.fields.findFields(tenant, layer, database, t))
                // a dropped column may carry the id of a table that was here before
                .filter(f -> f.getEngineFieldId() != null && f.getClassification() != null && !"dropped".equals(f.getStatus()))
                .collect(HashMap::new, (former, f) -> former.merge(f.getEngineFieldId(), new Former(f.getId(), f.getClassification()),
                        (a, b) -> CatalogRenames.rank(b.classification()) > CatalogRenames.rank(a.classification()) ? b : a));
    }

    /** Gives a column the classification its field id had, when it was on another row and is higher. */
    private Mono<Void> keepClassifications(Tenant tenant, Layer layer, Database database, Table table,
                                           Map<Integer, Former> former, Instant now) {
        if (former.isEmpty()) {
            return Mono.empty();
        }
        // Read whole before the first write: both are on the one connection of the transaction, and a write that waits behind
        // rows nobody asks for any more never comes back (it did, from the 33rd column).
        return this.fields.findFields(tenant, layer, database, table).collectList().flatMapMany(Flux::fromIterable)
                .concatMap(field -> {
                    Former was = field.getEngineFieldId() == null || "dropped".equals(field.getStatus()) ? null
                            : former.get(field.getEngineFieldId());
                    if (was == null || was.fieldId().equals(field.getId())
                            || CatalogRenames.rank(was.classification()) <= CatalogRenames.rank(field.getClassification())) {
                        return Mono.empty();
                    }
                    log.info("catalog {}: column {} of {} keeps the classification {} through a rename", tenant.getId(),
                            field.getTechnicalName(), table.getTechnicalName(), was.classification());
                    return this.fields.raiseClassification(tenant, table, field, was.classification(),
                            CatalogRenames.below(was.classification()), now);
                })
                .then();
    }

    /** As {@link #follow}, for the columns of a table. */
    private Mono<Map<String, Field>> followColumns(Tenant tenant, Table table, Map<String, Field> known,
                                                   List<EngineColumn> columns, boolean sameTable) {
        Instant now = this.instantFactory.now();
        // A field id only means something inside one table: another UUID under the same name reuses them. And
        // only a column that was there can have been renamed: a dropped one may carry the id of a former table.
        CatalogRenames.Moves moves = CatalogRenames.moves(known,
                f -> sameTable && !"dropped".equals(f.getStatus()) ? f.getEngineFieldId() : null, f -> true,
                Field::getEngineFormerName, Field::getEngineRenamedAt, now.minus(NAME_RETURN), columns, EngineColumn::name,
                EngineColumn::fieldId);
        moves.renamed().putAll(CatalogRenames.byCase(known.keySet(), columns.stream().map(EngineColumn::name).toList(), moves.all()));
        moves.all().forEach((old, next) -> log.info("catalog {}: column {} of {} renamed to {}, its governance follows", tenant.getId(),
                old, table.getTechnicalName(), next));
        return CatalogRenames.apply(known, moves, (field, name, former) -> this.fields
                .renameTechnical(tenant, table, field, name, former, now)
                .then(Mono.fromRunnable(() -> {
                    field.setName(Objects.equals(field.getName(), technicalName(field)) ? name : field.getName());
                    field.setTechnicalName(name);
                    field.setEngineFormerName(former);
                    field.setEngineRenamedAt(now);
                })));
    }

    private static String technicalName(Field field) {
        return field.getTechnicalName() == null ? field.getName() : field.getTechnicalName();
    }

    private static void applyEngine(Table table, EngineTable et, TableEngine engine, Instant now, Kind kind) {
        table.setFormat(et.format());
        try {
            table.setUri(et.location() == null ? null : URI.create(et.location()));
        } catch (IllegalArgumentException e) {
            table.setUri(null);
        }
        if (table.getUri() == null) {
            table.setUri(URI.create(kind.type() + ":" + java.net.URLEncoder.encode(engine.qualifiedName(), java.nio.charset.StandardCharsets.UTF_8)));
        }
        table.setEngine(engine);
        table.setQualifiedName(engine.qualifiedName());
        table.setProperties(et.properties() == null || et.properties().isEmpty() ? null : Map.copyOf(et.properties()));
        table.setEngineMetadataLocation(et.metadataLocation());
        // an unreadable table keeps the identity it was last seen with
        if (et.uuid() != null) {
            table.setEngineUuid(et.uuid());
        }
        table.setStatus("active");
        table.setDroppedAt(null);
        Metadata metadata = table.getMetadata() == null ? new Metadata() : table.getMetadata();
        if (et.snapshotId() != null) {
            metadata.set("iceberg_snapshot_id", String.valueOf(et.snapshotId()));
            metadata.set("iceberg_snapshot_at", et.snapshotAt() == null ? null : et.snapshotAt().toString());
        }
        table.setMetadata(metadata);
        table.setUpdated(now);
    }

    /** The writes that carry an engine table over to the catalog: created or updated; empty if left as is. */
    private Optional<Mono<Void>> upsert(Tenant tenant, Layer layer, Database database, Table known, EngineTable et,
                              Map<Integer, Former> former, Counts counts, Kind kind) {
        Instant now = this.instantFactory.now();
        // Iceberg: the technical catalog namespace is the database. Hive: the Hive database (and not the graal database,
        // which carries the connection as a suffix).
        String namespace = HIVE_LAYER.equals(layer.getTechnicalName()) && et.namespace() != null ? et.namespace() : database.getTechnicalName();
        TableEngine engine = new TableEngine(kind.engineCatalog(), namespace, et.name());
        if (known == null) {
            Table table = new Table();
            table.setId(UUID.randomUUID().toString());
            table.setName(et.name());
            table.setTechnicalName(et.name());
            table.setType(kind.type());
            table.setDescription(kind.description());
            table.setCreated(now);
            applyEngine(table, et, engine, now, kind);
            return Optional.of(this.tables.createTable(tenant, layer, database, table)
                    .flatMap(t -> columns(tenant, layer, database, t, et.columns(), false, counts, now)
                            .then(keepClassifications(tenant, layer, database, t, former, now)))
                    .doOnSuccess(v -> counts.created.incrementAndGet()));
        }
        // Unreadable (the storage did not answer): the row keeps what was last read, columns included.
        if (et.columns() == null) {
            counts.unchanged.incrementAndGet();
            return Optional.empty();
        }
        if ("active".equals(known.getStatus()) && et.metadataLocation() != null
                && Objects.equals(et.metadataLocation(), known.getEngineMetadataLocation()) && engine.equals(known.getEngine())
                // a row from before the identities were kept is read once, to receive them
                && (et.uuid() == null || et.uuid().equals(known.getEngineUuid()))) {
            counts.unchanged.incrementAndGet();
            return Optional.empty();
        }
        boolean sameTable = et.uuid() != null && et.uuid().equals(known.getEngineUuid());
        applyEngine(known, et, engine, now, kind);
        return Optional.of(this.tables.updateTechnical(tenant, database, known)
                .flatMap(t -> columns(tenant, layer, database, t, et.columns(), sameTable, counts, now)
                        .then(keepClassifications(tenant, layer, database, t, former, now)))
                .doOnSuccess(v -> counts.updated.incrementAndGet()));
    }

    /** The columns: added, retyped, or marked dropped; description, classification, tags and terms untouched. */
    private Mono<Void> columns(Tenant tenant, Layer layer, Database database, Table table, List<EngineColumn> columns,
                               boolean sameTable, Counts counts, Instant now) {
        // Iceberg only: elsewhere the field id is a position, which says nothing about identity.
        boolean identified = table.getEngineUuid() != null;
        List<EngineColumn> listed = columns == null ? List.of() : columns.stream()
                .filter(c -> c.name() != null && c.name().length() <= MAX_COLUMN_NAME).toList();
        return this.fields.findFields(tenant, layer, database, table).collectMap(CatalogSyncManager::technicalName)
                .flatMap(before -> followColumns(tenant, table, before, listed, sameTable))
                .flatMap(known -> {
                    Set<String> seen = new HashSet<>();
                    Flux<Field> writes = Flux.fromIterable(columns == null ? List.<EngineColumn>of() : columns).concatMap(c -> {
                        if (c.name() == null || c.name().length() > MAX_COLUMN_NAME) {
                            log.warn("catalog {}: column {} of {} ignored (name longer than {} characters)", tenant.getId(), c.name(),
                                    table.getTechnicalName(), MAX_COLUMN_NAME);
                            return Mono.empty();
                        }
                        seen.add(c.name());
                        Field old = known.get(c.name());
                        if (old == null) {
                            Field field = new Field();
                            field.setId(UUID.randomUUID().toString());
                            field.setName(c.name());
                            field.setTechnicalName(c.name());
                            field.setType(c.type());
                            field.setTrinoType(c.trinoType());
                            field.setNullable(!c.required());
                            field.setPosition(c.position());
                            field.setEngineFieldId(identified ? c.fieldId() : null);
                            field.setDescription(c.doc());
                            field.setStatus("active");
                            field.setCreated(now);
                            field.setUpdated(now);
                            return this.fields.createField(tenant, layer, database, table, field);
                        }
                        boolean same = Objects.equals(old.getType(), c.type()) && Objects.equals(old.getTrinoType(), c.trinoType())
                                && Objects.equals(old.getNullable(), !c.required()) && Objects.equals(old.getPosition(), c.position())
                                && (!identified || Objects.equals(old.getEngineFieldId(), c.fieldId()))
                                && "active".equals(old.getStatus());
                        if (same) {
                            return Mono.just(old);
                        }
                        old.setType(c.type());
                        old.setTrinoType(c.trinoType());
                        old.setNullable(!c.required());
                        old.setPosition(c.position());
                        if (identified) {
                            old.setEngineFieldId(c.fieldId());
                        }
                        old.setStatus("active");
                        old.setDroppedAt(null);
                        old.setUpdated(now);
                        return this.fields.updateTechnical(tenant, table, old);
                    });
                    Flux<Field> drops = Flux.defer(() -> Flux.fromIterable(known.values())
                            .filter(f -> !seen.contains(technicalName(f)) && !"dropped".equals(f.getStatus()))
                            .concatMap(f -> {
                                f.setStatus("dropped");
                                f.setDroppedAt(now);
                                f.setUpdated(now);
                                counts.fieldsDropped.incrementAndGet();
                                return this.fields.updateTechnical(tenant, table, f);
                            }));
                    return writes.thenMany(drops).then();
                });
    }

    private Mono<Void> dropMissing(Tenant tenant, Database database, Map<String, Table> known, List<EngineTable> listed, Counts counts) {
        Set<String> names = new HashSet<>();
        listed.forEach(t -> names.add(t.name()));
        Instant now = this.instantFactory.now();
        return Flux.fromIterable(known.values())
                .filter(t -> !names.contains(t.getTechnicalName()) && !"dropped".equals(t.getStatus()))
                .concatMap(t -> markDropped(tenant, database, t, now).doOnSuccess(v -> counts.dropped.incrementAndGet()))
                .then();
    }

    private Mono<Void> markDropped(Tenant tenant, Database database, Table table, Instant now) {
        table.setStatus("dropped");
        table.setDroppedAt(now);
        table.setUpdated(now);
        return this.tables.updateTechnical(tenant, database, table).then();
    }

    // --- the published Hive metastores (ADR 0106, lot H2b) ---------------------------------------------

    /** A harvested source: its tables (bounded), truncated or not, failed or not (nothing is then marked dropped). */
    private record Harvest(graal.systems.meta.adapter.ExternalCatalogAdapter.Source source, List<EngineTable> tables,
                           boolean truncated, boolean failed) {
    }

    /** {@code <base>__<first 8 characters of the connection>}: unique per tenant, readable. */
    static String hiveDatabase(String database, String connectionId) {
        String suffix = connectionId == null ? "" : connectionId.replace("-", "");
        return database + "__" + suffix.substring(0, Math.min(8, suffix.length()));
    }

    private Mono<CatalogSynchronization> roundExternal(Tenant tenant, String trigger, Instant started) {
        graal.systems.meta.adapter.ExternalCatalogAdapter source = external();
        int max = this.maxTables;
        Counts counts = new Counts();
        return source.sources(tenant)
                .concatMap(s -> source.harvest(tenant, s, max)
                        .map(listed -> new Harvest(s, listed.size() > max ? listed.subList(0, max) : listed, listed.size() > max, false))
                        // unpublished or deleted between the list and the harvest: as if absent
                        .switchIfEmpty(Mono.fromSupplier(() -> new Harvest(s, List.of(), false, false)))
                        .onErrorResume(e -> {
                            // an unreachable source does not stop the others; its tables are NOT marked dropped
                            log.warn("catalog {}: metastore {} unreadable this round: {}", tenant.getId(), s.id(), e.getClass().getSimpleName());
                            return Mono.just(new Harvest(s, List.of(), false, true));
                        }))
                .collectList()
                .flatMap(harvests -> this.layers.findLayerByIdOrName(tenant, HIVE_LAYER)
                        .map(java.util.Optional::of)
                        .defaultIfEmpty(java.util.Optional.empty())
                        .flatMap(existing -> {
                            int seen = harvests.stream().mapToInt(h -> h.tables().size()).sum();
                            boolean truncated = harvests.stream().anyMatch(Harvest::truncated);
                            boolean failed = harvests.stream().anyMatch(Harvest::failed);
                            if (existing.isEmpty() && seen == 0) {
                                return Mono.just(report(HIVE_LAYER, trigger, started, 0, counts, truncated));
                            }
                            return layer(tenant, existing.orElse(null), HIVE_LAYER, "Tables of the Hive metastores published by the projects (ADR 0106)")
                                    .flatMap(layer -> Flux.fromIterable(harvests)
                                            .concatMap(h -> harvestInto(tenant, layer, h, counts))
                                            .then(Mono.defer(() -> failed ? Mono.empty() : dropUnpublished(tenant, layer, harvests, counts))))
                                    .then(Mono.fromSupplier(() -> report(HIVE_LAYER, trigger, started, seen, counts, truncated)));
                        }));
    }

    /** The tables of a source, Hive database by Hive database; those gone from a database are marked dropped. */
    private Mono<Void> harvestInto(Tenant tenant, Layer layer, Harvest h, Counts counts) {
        if (h.failed()) {
            return Mono.empty();
        }
        Kind kind = new Kind("hive", "Table Hive (" + h.source().name() + ")", HIVE_LAYER);
        Map<String, List<EngineTable>> byDatabase = new LinkedHashMap<>();
        h.tables().forEach(t -> byDatabase.computeIfAbsent(t.namespace(), k -> new java.util.ArrayList<>()).add(t));
        // a Hive database of this source that was emptied (or gone) keeps its graal database: its tables become dropped
        return this.databases.findDatabases(tenant, layer)
                .filter(d -> d.getTechnicalName() != null && d.getTechnicalName().endsWith(hiveDatabase("", h.source().id())))
                .doOnNext(d -> byDatabase.putIfAbsent(d.getTechnicalName().substring(0, d.getTechnicalName().length()
                        - hiveDatabase("", h.source().id()).length()), new java.util.ArrayList<>()))
                .then(Mono.defer(() -> Flux.fromIterable(byDatabase.entrySet())
                        .concatMap(entry -> {
                            String technical = hiveDatabase(entry.getKey(), h.source().id());
                            return database(tenant, layer, technical, entry.getKey() + " (" + h.source().name() + ")",
                                    "Hive database " + entry.getKey() + " of metastore " + h.source().name())
                                    .flatMap(database -> this.tables.findTables(tenant, layer, database)
                                            .collectMap(Table::getTechnicalName)
                                            .flatMap(before -> write(tenant, layer, database, before, entry.getValue(), false, counts, kind))
                                            .flatMap(known -> h.truncated() ? Mono.empty()
                                                    : dropMissing(tenant, database, known, entry.getValue(), counts)));
                        })
                        .then()));
    }

    /** The databases of a source that is no longer published (unpublished, deleted): all their tables become dropped. */
    private Mono<Void> dropUnpublished(Tenant tenant, Layer layer, List<Harvest> harvests, Counts counts) {
        Set<String> suffixes = new HashSet<>();
        harvests.forEach(h -> suffixes.add(hiveDatabase("", h.source().id())));
        Instant now = this.instantFactory.now();
        return this.databases.findDatabases(tenant, layer)
                .filter(d -> d.getTechnicalName() != null && suffixes.stream().noneMatch(d.getTechnicalName()::endsWith))
                .concatMap(d -> this.tables.findTables(tenant, layer, d)
                        .filter(t -> !"dropped".equals(t.getStatus()))
                        .concatMap(t -> markDropped(tenant, d, t, now).doOnSuccess(v -> counts.dropped.incrementAndGet())))
                .then();
    }

    // --- an event ---------------------------------------------------------------------------------

    @Override
    public Mono<EngineTable> onTableChanged(Tenant tenant, String namespace, String name) {
        TechnicalCatalogAdapter tech = technical();
        if (!tech.enabled() || namespace == null || !namespace.equals(tech.namespace(tenant)) || name == null) {
            return Mono.empty();
        }
        return Mono.defer(() -> tech.loadTable(tenant, namespace, name))
                .map(java.util.Optional::of)
                .defaultIfEmpty(java.util.Optional.empty())
                .flatMap(engineTable -> carryOver(tenant, namespace, name, engineTable).then(Mono.justOrEmpty(engineTable)))
                // Many ask for a table nobody has seen yet: all but one start again from the row that one wrote.
                .retryWhen(Retry.max(MAX_REPLAYS).filter(CatalogSyncManager::overtaken)
                        .onRetryExhaustedThrow((retries, last) -> last.failure()));
    }

    private Mono<Void> carryOver(Tenant tenant, String namespace, String name, Optional<EngineTable> engineTable) {
        return this.layers.findLayerByIdOrName(tenant, LAYER)
                .map(Optional::of)
                .defaultIfEmpty(Optional.empty())
                .flatMap(existing -> existing.isEmpty() && engineTable.isEmpty() ? Mono.empty() : layer(tenant, existing.orElse(null)))
                .flatMap(layer -> database(tenant, layer, namespace)
                        .flatMap(database -> this.tables.findTables(tenant, layer, database)
                                .collectMap(Table::getTechnicalName)
                                .flatMap(before -> {
                                    Table known = before.get(name);
                                    if (engineTable.isEmpty()) {
                                        return known == null || "dropped".equals(known.getStatus()) ? Mono.empty()
                                                : markDropped(tenant, database, known, this.instantFactory.now());
                                    }
                                    EngineTable et = engineTable.get();
                                    if (known != null && known.getEngineUuid() != null && et.uuid() != null
                                            && !known.getEngineUuid().equals(et.uuid())) {
                                        // Another table under this name: the former one may live under a new one, which only
                                        // the whole list tells. A reader does not wait for that, nor holds its lease.
                                        requestReconcile(tenant, CatalogSynchronization.EVENT);
                                        return Mono.empty();
                                    }
                                    return write(tenant, layer, database, before, List.of(et), true, new Counts(), iceberg()).then();
                                })));
    }
}
