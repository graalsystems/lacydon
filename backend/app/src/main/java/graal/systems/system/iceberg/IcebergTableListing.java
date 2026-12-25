package graal.systems.system.iceberg;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import graal.systems.core.Tenant;
import graal.systems.core.catalog.EngineColumn;
import graal.systems.core.catalog.EngineTable;
import graal.systems.core.catalog.TableSnapshot;
import graal.systems.core.catalog.TableStatistics;
import graal.systems.core.reactive.Blocking;
import graal.systems.system.TenantSchemas;
import graal.systems.system.adapter.IcebergTableCatalogAdapter;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.apache.iceberg.BlobMetadata;
import org.apache.iceberg.DataFile;
import org.apache.iceberg.FileScanTask;
import org.apache.iceberg.HasTableOperations;
import org.apache.iceberg.PartitionField;
import org.apache.iceberg.Schema;
import org.apache.iceberg.Snapshot;
import org.apache.iceberg.SortField;
import org.apache.iceberg.StatisticsFile;
import org.apache.iceberg.Table;
import org.apache.iceberg.catalog.Catalog;
import org.apache.iceberg.catalog.Namespace;
import org.apache.iceberg.catalog.SupportsNamespaces;
import org.apache.iceberg.catalog.TableIdentifier;
import org.apache.iceberg.exceptions.NoSuchNamespaceException;
import org.apache.iceberg.exceptions.NoSuchTableException;
import org.apache.iceberg.io.CloseableIterable;
import org.apache.iceberg.types.Comparators;
import org.apache.iceberg.types.Conversions;
import org.apache.iceberg.types.Type;
import org.apache.iceberg.types.Types;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * Reading the Iceberg tables of the tenant's namespace ({@code t_<tenant>}) in the platform
 * catalog: list, single table (columns with normalized types, properties, metadata file),
 * snapshot history, statistics. Read-only, blocking (JDBC, metadata and manifests
 * on S3): on an elastic thread ({@link Blocking}).
 *
 * <p>The namespace is ALWAYS {@link TenantSchemas#of} of the tenant: no method receives one.</p>
 */
@Slf4j
public class IcebergTableListing implements IcebergTableCatalogAdapter {

    /** Beyond this, column metrics are read only from the first files ({@code complete=false}). */
    static final int MAX_FILES = 10_000;
    static final int MAX_BOUND = 128;
    /** Statistics kept in memory, per replica (security review of 2026-10-20). */
    static final int STATISTICS_CACHE_SIZE = 256;

    private final Supplier<Catalog> catalog;
    private final BooleanSupplier enabled;
    /** ADR 0087: in {@code rest} mode, Polaris is the source; {@code null} = JDBC catalog only. */
    private final PolarisCatalog polaris;
    /** ADR 0136: an add-on module governs who sees what of the tables. */
    private final BooleanSupplier governed;

    /**
     * The statistics key: (tenant, table, snapshot) and the current metadata file. A
     * snapshot's manifests do not change; the metadata file, however, does change without a new
     * snapshot when the schema evolves or an ANALYZE adds a statistics file (NDV) — so it
     * is in the key. Before: every call re-read ALL the manifests (up to {@value #MAX_FILES}
     * files), which a catalog reader could replay at will. Governed or not: not the same check.
     */
    record StatisticsKey(String tenant, String table, long snapshotId, String metadataLocation, boolean governed) {
    }

    private final Cache<StatisticsKey, TableStatistics> statisticsCache = CacheBuilder.newBuilder()
            .maximumSize(STATISTICS_CACHE_SIZE)
            .expireAfterWrite(java.time.Duration.ofHours(6))
            .build();

    /**
     * Refusals of the manifest check ({@code rest} mode, or governed reads), under the same key: a refused snapshot
     * does not get its manifest list re-read on every call (security review of 6821dfd2).
     */
    private final Cache<StatisticsKey, RuntimeException> refusedStatistics = CacheBuilder.newBuilder()
            .maximumSize(STATISTICS_CACHE_SIZE)
            .expireAfterWrite(java.time.Duration.ofHours(6))
            .build();

    /** Beyond this, statistics are returned partial ({@code complete=false}), as beyond {@value #MAX_FILES} files. */
    static final java.time.Duration MAX_STATISTICS_TIME = java.time.Duration.ofSeconds(60);

    public IcebergTableListing(IcebergCatalogs catalogs) {
        this(catalogs, null);
    }

    public IcebergTableListing(IcebergCatalogs catalogs, PolarisCatalog polaris) {
        this(catalogs, polaris, () -> false);
    }

    public IcebergTableListing(IcebergCatalogs catalogs, PolarisCatalog polaris, BooleanSupplier governed) {
        this(catalogs::catalog, catalogs::enabled, polaris, governed);
    }

    /** For tests: a supplied catalog (InMemoryCatalog). */
    public IcebergTableListing(Supplier<Catalog> catalog, BooleanSupplier enabled) {
        this(catalog, enabled, null, () -> false);
    }

    IcebergTableListing(Supplier<Catalog> catalog, BooleanSupplier enabled, PolarisCatalog polaris, BooleanSupplier governed) {
        this.catalog = catalog;
        this.enabled = enabled;
        this.polaris = polaris;
        this.governed = governed;
    }

    /** The switchover flag (ADR 0084): graal's catalog is read from Polaris. */
    private boolean rest() {
        return this.polaris != null && this.polaris.rest();
    }

    @Override
    public boolean enabled() {
        return rest() ? this.polaris.enabled() : this.enabled.getAsBoolean();
    }

    private static Namespace namespace(Tenant tenant) {
        return Namespace.of(TenantSchemas.of(tenant));
    }

    /**
     * The tenant's table, or {@code null} if it does not exist. Blocking. In {@code rest} mode
     * (ADR 0087), the one Polaris points to: the JDBC catalog is no longer the source after the switchover.
     */
    private Table load(Tenant tenant, String name) {
        if (rest()) {
            try {
                return this.polaris.tenantTable(tenant, name);
            } catch (PolarisClient.PolarisException e) {
                // Polaris unreachable or in error: an EXPLICIT 503, not an unknown 500 (k3d POC of 2026-10-23, D2).
                log.warn("Iceberg table {}.{} unreadable in Polaris: {}", TenantSchemas.of(tenant), name, e.getMessage());
                throw new graal.systems.core.ServiceUnavailableException("iceberg.polaris");
            }
        }
        try {
            return this.catalog.get().loadTable(TableIdentifier.of(namespace(tenant), name));
        } catch (NoSuchTableException | NoSuchNamespaceException e) {
            return null;
        }
    }

    @Override
    public Flux<EngineTable> listTables(Tenant tenant, int max) {
        if (!enabled()) {
            return Flux.empty();
        }
        if (rest()) {
            return Blocking.callMany(() -> {
                List<EngineTable> tables = new ArrayList<>();
                List<tools.jackson.databind.JsonNode> loaded;
                try {
                    loaded = this.polaris.tenantTables(tenant, max);
                } catch (PolarisClient.PolarisException e) {
                    log.warn("Iceberg tables of {} unreadable in Polaris: {}", TenantSchemas.of(tenant), e.getMessage());
                    throw new graal.systems.core.ServiceUnavailableException("iceberg.polaris");
                }
                for (tools.jackson.databind.JsonNode t : loaded) {
                    tables.add(fromRestCatalog(TenantSchemas.of(tenant), t));
                }
                return tables;
            });
        }
        return Blocking.callMany(() -> {
            Namespace namespace = namespace(tenant);
            Catalog c = this.catalog.get();
            List<EngineTable> tables = new ArrayList<>();
            if (c instanceof SupportsNamespaces namespaces && !namespaces.namespaceExists(namespace)) {
                return tables;
            }
            List<TableIdentifier> ids;
            try {
                ids = c.listTables(namespace);
            } catch (NoSuchNamespaceException e) {
                return tables;
            }
            for (TableIdentifier id : ids) {
                if (tables.size() >= max) {
                    break;
                }
                try {
                    tables.add(describe(namespace.toString(), id.name(), c.loadTable(id)));
                } catch (NoSuchTableException e) {
                    // deleted between the list and the read: it is gone
                } catch (RuntimeException e) {
                    // An unreadable table (metadata missing on S3) has not "disappeared": it is reported
                    // without columns rather than left to be marked dropped.
                    log.warn("Iceberg table {} unreadable for the catalog: {}", id, e.getClass().getSimpleName());
                    tables.add(new EngineTable(namespace.toString(), id.name(), null, null, null, null, null, null, Map.of()));
                }
            }
            return tables;
        });
    }

    @Override
    public Mono<EngineTable> loadTable(Tenant tenant, String name) {
        if (!enabled()) {
            return Mono.empty();
        }
        return Blocking.call(() -> {
            Table table = load(tenant, name);
            return table == null ? null : describe(namespace(tenant).toString(), name, table);
        });
    }

    static EngineTable describe(String namespace, String name, Table table) {
        Snapshot snapshot = table.currentSnapshot();
        String metadataLocation = metadataLocation(table);
        return new EngineTable(namespace, name, table.location(), table.properties().getOrDefault("write.format.default", "parquet"),
                columns(table.schema()),
                snapshot == null ? null : snapshot.snapshotId(),
                snapshot == null ? null : Instant.ofEpochMilli(snapshot.timestampMillis()),
                metadataLocation, Map.copyOf(table.properties()), uuid(table));
    }

    private static String uuid(Table table) {
        return table instanceof HasTableOperations ops && ops.operations().current() != null
                ? ops.operations().current().uuid() : null;
    }

    private static List<EngineColumn> columns(Schema schema) {
        List<EngineColumn> columns = new ArrayList<>();
        List<Types.NestedField> fields = schema.columns();
        for (int i = 0; i < fields.size(); i++) {
            Types.NestedField c = fields.get(i);
            columns.add(new EngineColumn(c.fieldId(), c.name(), IcebergTypes.normalize(c.type()), IcebergTypes.trino(c.type()), c.isRequired(), i, c.doc()));
        }
        return columns;
    }

    /**
     * A {@code loadTable} response from the REST catalog (Polaris, ADR 0087) → the same record as from the JDBC
     * catalog: the CURRENT schema re-read by Iceberg ({@code SchemaParser}, same normalized types), the
     * latest snapshot, the metadata file and the properties. An unreadable response is not
     * a "disappeared" table: it is reported without columns (as in JDBC), never skipped — the
     * synchronization would mark it {@code dropped}.
     */
    static EngineTable fromRestCatalog(String namespace, tools.jackson.databind.JsonNode response) {
        String name = response.path("graal-table-name").asString("");
        tools.jackson.databind.JsonNode m = response.path("metadata");
        try {
            int current = m.path("current-schema-id").asInt(0);
            tools.jackson.databind.JsonNode schemaNode = null;
            for (tools.jackson.databind.JsonNode s : m.path("schemas")) {
                if (s.path("schema-id").asInt(-1) == current) {
                    schemaNode = s;
                }
            }
            if (schemaNode == null) {
                schemaNode = m.path("schema");
            }
            Schema schema = org.apache.iceberg.SchemaParser.fromJson(schemaNode.toString());
            long snapshotId = m.path("current-snapshot-id").asLong(-1);
            Instant snapshotAt = null;
            for (tools.jackson.databind.JsonNode sn : m.path("snapshots")) {
                if (sn.path("snapshot-id").asLong(-2) == snapshotId) {
                    snapshotAt = Instant.ofEpochMilli(sn.path("timestamp-ms").asLong(0));
                }
            }
            Map<String, String> properties = new LinkedHashMap<>();
            for (Map.Entry<String, tools.jackson.databind.JsonNode> p : m.path("properties").properties()) {
                properties.put(p.getKey(), p.getValue().asString(""));
            }
            String metadataLocation = response.path("metadata-location").asString("");
            return new EngineTable(namespace, name, m.path("location").asString(""),
                    properties.getOrDefault("write.format.default", "parquet"), columns(schema),
                    snapshotId < 0 ? null : snapshotId, snapshotId < 0 ? null : snapshotAt,
                    metadataLocation.isBlank() ? null : metadataLocation, Map.copyOf(properties),
                    m.path("table-uuid").asString("").isBlank() ? null : m.path("table-uuid").asString(""));
        } catch (RuntimeException e) {
            log.warn("Iceberg table {}.{} (REST catalog) unreadable for the catalog: {}", namespace, name, e.getClass().getSimpleName());
            return new EngineTable(namespace, name, null, null, null, null, null, null, Map.of());
        }
    }

    // --- history ---------------------------------------------------------------------------------

    @Override
    public Flux<TableSnapshot> snapshots(Tenant tenant, String name, int limit) {
        if (!enabled()) {
            return Flux.empty();
        }
        return Blocking.callMany(() -> {
            Table table = load(tenant, name);
            if (table == null) {
                return List.<TableSnapshot>of();
            }
            Snapshot current = table.currentSnapshot();
            List<Snapshot> all = new ArrayList<>();
            table.snapshots().forEach(all::add);
            all.sort(Comparator.comparingLong(Snapshot::timestampMillis).thenComparingLong(Snapshot::sequenceNumber).reversed());
            List<TableSnapshot> out = new ArrayList<>();
            for (Snapshot s : all.subList(0, Math.min(limit, all.size()))) {
                out.add(snapshot(s, current != null && current.snapshotId() == s.snapshotId()));
            }
            return out;
        });
    }

    static TableSnapshot snapshot(Snapshot s, boolean current) {
        Map<String, String> m = s.summary() == null ? Map.of() : s.summary();
        TableSnapshot.Summary summary = new TableSnapshot.Summary(number(m, "added-records"), number(m, "deleted-records"),
                number(m, "total-records"), number(m, "added-data-files"), number(m, "deleted-data-files"), number(m, "total-data-files"),
                number(m, "added-files-size"), number(m, "removed-files-size"), number(m, "total-files-size"));
        return new TableSnapshot(String.valueOf(s.snapshotId()), s.parentId() == null ? null : String.valueOf(s.parentId()),
                Instant.ofEpochMilli(s.timestampMillis()), s.operation(), current, s.schemaId(), summary);
    }

    private static Long number(Map<String, String> summary, String key) {
        String value = summary.get(key);
        if (value == null) {
            return null;
        }
        try {
            return Long.parseLong(value.strip());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    // --- statistics ---------------------------------------------------------------------------------

    @Override
    public Mono<TableStatistics> statistics(Tenant tenant, String name) {
        if (!enabled()) {
            return Mono.empty();
        }
        return Blocking.call(() -> {
            Table table = load(tenant, name);
            if (table == null) {
                return null;
            }
            Snapshot snapshot = table.currentSnapshot();
            if (snapshot == null) {
                // an empty table: nothing to re-read, nothing to keep
                return statistics(table, MAX_FILES);
            }
            boolean ownFilesOnly = this.governed.getAsBoolean();
            StatisticsKey key = new StatisticsKey(tenant.getId(), name, snapshot.snapshotId(), metadataLocation(table), ownFilesOnly);
            TableStatistics cached = this.statisticsCache.getIfPresent(key);
            if (cached != null) {
                return cached;
            }
            if (rest() || ownFilesOnly) {
                RuntimeException refused = this.refusedStatistics.getIfPresent(key);
                if (refused != null) {
                    throw refused;
                }
                try {
                    if (ownFilesOnly) {
                        // A commit can name the manifests of another table: read with the platform's account, its bounds would
                        // be shown as this one's, whatever is hidden of it.
                        PolarisCatalog.checkManifests(table, directories(table), PolarisCatalog.MAX_MANIFEST_LIST_BYTES,
                                IcebergRestHandler.MAX_MANIFESTS_PER_COMMIT);
                    } else {
                        this.polaris.checkCurrentManifests(tenant, table);
                    }
                } catch (org.apache.iceberg.exceptions.ForbiddenException | org.apache.iceberg.exceptions.BadRequestException e) {
                    this.refusedStatistics.put(key, e);
                    throw e;
                }
            }
            TableStatistics computed = statistics(table, MAX_FILES);
            this.statisticsCache.put(key, computed);
            return computed;
        });
    }

    /** Where the table keeps its own files: its location and its write paths. */
    private static List<String> directories(Table table) {
        return Stream.concat(Stream.of(table.location()), IcebergRestHandler.LOCATION_PROPERTIES.stream().map(table.properties()::get))
                .filter(Objects::nonNull)
                .map(location -> StringUtils.stripEnd(location.replaceFirst("^s3a?://", "s3://"), "/") + "/")
                .toList();
    }

    private static String metadataLocation(Table table) {
        return table instanceof HasTableOperations ops && ops.operations().current() != null
                ? ops.operations().current().metadataFileLocation() : null;
    }

    /** A column being aggregated. */
    private static final class Acc {
        final Types.NestedField field;
        Long values;
        Long nulls;
        Long nans;
        Long size;
        Object min;
        Object max;
        Long ndv;

        Acc(Types.NestedField field) {
            this.field = field;
        }
    }

    private static Long add(Long total, Long value) {
        if (value == null) {
            return total;
        }
        return total == null ? value : total + value;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    static TableStatistics statistics(Table table, int maxFiles) {
        Schema schema = table.schema();
        Snapshot snapshot = table.currentSnapshot();
        Map<String, String> summary = snapshot == null || snapshot.summary() == null ? Map.of() : snapshot.summary();
        List<TableStatistics.PartitionField> spec = new ArrayList<>();
        for (PartitionField p : table.spec().fields()) {
            spec.add(new TableStatistics.PartitionField(p.name(), schema.findColumnName(p.sourceId()), p.transform().toString()));
        }
        List<TableStatistics.SortField> sort = new ArrayList<>();
        for (SortField f : table.sortOrder().fields()) {
            sort.add(new TableStatistics.SortField(schema.findColumnName(f.sourceId()), f.transform().toString(),
                    f.direction().name().toLowerCase(java.util.Locale.ROOT),
                    f.nullOrder().name().toLowerCase(java.util.Locale.ROOT).replace('_', '-')));
        }
        Map<Integer, Acc> columns = new LinkedHashMap<>();
        for (Types.NestedField f : schema.columns()) {
            columns.put(f.fieldId(), new Acc(f));
        }
        long files = 0;
        boolean complete = true;
        long records = 0;
        long bytes = 0;
        long deletes = 0;
        if (snapshot != null) {
            Instant deadline = Instant.now().plus(MAX_STATISTICS_TIME);
            try (CloseableIterable<FileScanTask> tasks = table.newScan().includeColumnStats().planFiles()) {
                for (FileScanTask task : tasks) {
                    if (files >= maxFiles || ((files & 255) == 0 && Instant.now().isAfter(deadline))) {
                        complete = false;
                        break;
                    }
                    files++;
                    DataFile file = task.file();
                    records += file.recordCount();
                    bytes += file.fileSizeInBytes();
                    deletes += task.deletes() == null ? 0 : task.deletes().size();
                    for (Acc acc : columns.values()) {
                        int id = acc.field.fieldId();
                        acc.values = add(acc.values, file.valueCounts() == null ? null : file.valueCounts().get(id));
                        acc.nulls = add(acc.nulls, file.nullValueCounts() == null ? null : file.nullValueCounts().get(id));
                        acc.nans = add(acc.nans, file.nanValueCounts() == null ? null : file.nanValueCounts().get(id));
                        acc.size = add(acc.size, file.columnSizes() == null ? null : file.columnSizes().get(id));
                        if (acc.field.type().isPrimitiveType()) {
                            Comparator comparator = Comparators.forType(acc.field.type().asPrimitiveType());
                            Object lower = bound(acc.field.type(), file.lowerBounds() == null ? null : file.lowerBounds().get(id));
                            Object upper = bound(acc.field.type(), file.upperBounds() == null ? null : file.upperBounds().get(id));
                            if (lower != null && (acc.min == null || comparator.compare(lower, acc.min) < 0)) {
                                acc.min = lower;
                            }
                            if (upper != null && (acc.max == null || comparator.compare(upper, acc.max) > 0)) {
                                acc.max = upper;
                            }
                        }
                    }
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            // NDV: a statistics file (Puffin, written by Trino's ANALYZE) of the current snapshot
            for (StatisticsFile stats : table.statisticsFiles()) {
                if (stats.snapshotId() != snapshot.snapshotId()) {
                    continue;
                }
                for (BlobMetadata blob : stats.blobMetadata()) {
                    String ndv = blob.properties() == null ? null : blob.properties().get("ndv");
                    if (ndv != null && blob.fields() != null && blob.fields().size() == 1 && columns.containsKey(blob.fields().get(0))) {
                        try {
                            columns.get(blob.fields().get(0)).ndv = Long.parseLong(ndv.strip());
                        } catch (NumberFormatException ignored) {
                            // an unreadable property is not a statistic
                        }
                    }
                }
            }
        }
        List<TableStatistics.ColumnStatistics> out = new ArrayList<>();
        for (Acc acc : columns.values()) {
            out.add(new TableStatistics.ColumnStatistics(acc.field.name(), acc.field.fieldId(), acc.values, acc.nulls, acc.nans, acc.ndv,
                    render(acc.field.type(), acc.min), render(acc.field.type(), acc.max), acc.size));
        }
        Long recordCount = summary.containsKey("total-records") ? number(summary, "total-records") : (snapshot == null ? 0L : records);
        Long fileCount = summary.containsKey("total-data-files") ? number(summary, "total-data-files") : (snapshot == null ? 0L : files);
        Long size = summary.containsKey("total-files-size") ? number(summary, "total-files-size") : (snapshot == null ? 0L : bytes);
        Long deleteFiles = summary.containsKey("total-delete-files") ? number(summary, "total-delete-files") : deletes;
        return new TableStatistics(snapshot == null ? null : String.valueOf(snapshot.snapshotId()), recordCount, fileCount, deleteFiles, size,
                spec, sort, out, files, complete, Instant.now());
    }

    private static Object bound(Type type, ByteBuffer buffer) {
        if (buffer == null) {
            return null;
        }
        try {
            Object value = Conversions.fromByteBuffer(type, buffer.duplicate());
            return value instanceof CharSequence cs ? cs.toString() : value;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** A readable bound: dates and timestamps in ISO-8601, binary omitted, string truncated. */
    static String render(Type type, Object value) {
        if (value == null) {
            return null;
        }
        String text = switch (type.typeId()) {
            case DATE -> LocalDate.ofEpochDay(((Number) value).longValue()).toString();
            case TIME -> LocalTime.ofNanoOfDay(((Number) value).longValue() * 1000).toString();
            case TIMESTAMP -> {
                long micros = ((Number) value).longValue();
                Instant instant = Instant.ofEpochSecond(Math.floorDiv(micros, 1_000_000L), Math.floorMod(micros, 1_000_000L) * 1000);
                yield ((Types.TimestampType) type).shouldAdjustToUTC() ? instant.toString() : instant.toString().replace("Z", "");
            }
            case TIMESTAMP_NANO -> {
                long nanos = ((Number) value).longValue();
                Instant instant = Instant.ofEpochSecond(Math.floorDiv(nanos, 1_000_000_000L), Math.floorMod(nanos, 1_000_000_000L));
                yield ((Types.TimestampNanoType) type).shouldAdjustToUTC() ? instant.toString() : instant.toString().replace("Z", "");
            }
            case FIXED, BINARY -> null;
            default -> String.valueOf(value);
        };
        if (text == null) {
            return null;
        }
        return text.length() > MAX_BOUND ? text.substring(0, MAX_BOUND) : text;
    }
}
