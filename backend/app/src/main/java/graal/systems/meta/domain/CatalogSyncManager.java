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
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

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
 * <h2>Several replicas</h2>
 * <p>One LEASE per tenant and per layer ({@code s_meta.catalog_sync}, taken by an atomic write):
 * a single replica synchronizes a tenant at a time. A request that arrives during a pass is noted,
 * and the holder replays the pass (at most {@value #MAX_REPLAYS} times): the table a run has just written
 * does not wait for the next period. The periodic pass runs only on the LEADER replica
 * ({@link CatalogSyncScheduler}).</p>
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
                        // The detail stays on the server (log); the report, readable by any catalog reader and
                        // kept in the database, carries only the generic code (security review of 2026-10-20).
                        log.error("catalog {}: synchronization with the technical catalog failed ({}, triggered by {}, started at {})",
                                tenant.getId(), SYNCHRONIZATION_FAILED, trigger, started, e);
                        return Mono.just(new CatalogSynchronization(layerName, CatalogSynchronization.FAILED, trigger, started, this.instantFactory.now(),
                                0, 0, 0, 0, 0, 0, false, SYNCHRONIZATION_FAILED));
                    })
                    .flatMap(report -> this.state.release(tenant, layerName, owner, report)
                            .flatMap(again -> again && replay < MAX_REPLAYS
                                    ? reconcile(tenant, trigger, replay + 1, layerName)
                                    : Mono.just(report)));
        });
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
                                                .flatMap(known -> Flux.fromIterable(engineTables)
                                                        .concatMap(et -> upsert(tenant, layer, database, known.get(et.name()), et, counts, iceberg()))
                                                        .then(Mono.defer(() -> truncated ? Mono.empty()
                                                                : dropMissing(tenant, database, known, engineTables, counts))))))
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

    /** An engine table carried over to the catalog: created, updated (technical columns) or left as is. */
    Mono<Void> upsert(Tenant tenant, Layer layer, Database database, Table known, EngineTable et, Counts counts) {
        return upsert(tenant, layer, database, known, et, counts, iceberg());
    }

    Mono<Void> upsert(Tenant tenant, Layer layer, Database database, Table known, EngineTable et, Counts counts, Kind kind) {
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
            return this.tables.createTable(tenant, layer, database, table)
                    .flatMap(t -> columns(tenant, layer, database, t, et.columns(), counts, now))
                    .doOnSuccess(v -> counts.created.incrementAndGet());
        }
        if ("active".equals(known.getStatus()) && et.metadataLocation() != null
                && Objects.equals(et.metadataLocation(), known.getEngineMetadataLocation()) && engine.equals(known.getEngine())
                // a row from before the identities were kept is read once, to receive them
                && (et.uuid() == null || et.uuid().equals(known.getEngineUuid()))) {
            counts.unchanged.incrementAndGet();
            return Mono.empty();
        }
        applyEngine(known, et, engine, now, kind);
        return this.tables.updateTechnical(tenant, database, known)
                .flatMap(t -> columns(tenant, layer, database, t, et.columns(), counts, now))
                .doOnSuccess(v -> counts.updated.incrementAndGet());
    }

    /** The columns: added, retyped, or marked dropped; description, classification, tags and terms untouched. */
    private Mono<Void> columns(Tenant tenant, Layer layer, Database database, Table table, List<EngineColumn> columns, Counts counts, Instant now) {
        // Iceberg only: elsewhere the field id is a position, which says nothing about identity.
        boolean identified = table.getEngineUuid() != null;
        return this.fields.findFields(tenant, layer, database, table).collectMap(f -> f.getTechnicalName() == null ? f.getName() : f.getTechnicalName())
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
                            .filter(f -> !seen.contains(f.getTechnicalName() == null ? f.getName() : f.getTechnicalName()) && !"dropped".equals(f.getStatus()))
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
        Map<String, List<EngineTable>> byDatabase = new java.util.LinkedHashMap<>();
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
                                            .flatMap(known -> Flux.fromIterable(entry.getValue())
                                                    .concatMap(et -> upsert(tenant, layer, database, known.get(et.name()), et, counts, kind))
                                                    .then(Mono.defer(() -> h.truncated() ? Mono.empty()
                                                            : dropMissing(tenant, database, known, entry.getValue(), counts)))));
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
    public Mono<Void> onTableChanged(Tenant tenant, String namespace, String name) {
        TechnicalCatalogAdapter tech = technical();
        if (!tech.enabled() || namespace == null || !namespace.equals(tech.namespace(tenant)) || name == null) {
            return Mono.empty();
        }
        Counts counts = new Counts();
        return tech.loadTable(tenant, namespace, name)
                .map(java.util.Optional::of)
                .defaultIfEmpty(java.util.Optional.empty())
                .flatMap(engineTable -> this.layers.findLayerByIdOrName(tenant, LAYER)
                        .map(java.util.Optional::of)
                        .defaultIfEmpty(java.util.Optional.empty())
                        .flatMap(existing -> {
                            if (existing.isEmpty() && engineTable.isEmpty()) {
                                return Mono.empty();
                            }
                            return layer(tenant, existing.orElse(null)).flatMap(layer -> database(tenant, layer, namespace)
                                    .flatMap(database -> this.tables.findTableByIdOrName(tenant, layer, database, name)
                                            .map(java.util.Optional::of)
                                            .defaultIfEmpty(java.util.Optional.empty())
                                            .flatMap(known -> engineTable.isPresent()
                                                    ? upsert(tenant, layer, database, known.orElse(null), engineTable.get(), counts, iceberg())
                                                    : known.filter(t -> !"dropped".equals(t.getStatus()))
                                                    .map(t -> markDropped(tenant, database, t, this.instantFactory.now()))
                                                    .orElse(Mono.empty()))));
                        }));
    }
}
