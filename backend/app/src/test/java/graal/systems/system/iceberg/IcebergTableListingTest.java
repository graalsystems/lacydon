package graal.systems.system.iceberg;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.core.catalog.EngineColumn;
import graal.systems.core.catalog.EngineTable;
import graal.systems.core.catalog.TableSnapshot;
import graal.systems.core.catalog.TableStatistics;
import org.apache.iceberg.DataFile;
import org.apache.iceberg.DataFiles;
import org.apache.iceberg.GenericBlobMetadata;
import org.apache.iceberg.GenericStatisticsFile;
import org.apache.iceberg.Metrics;
import org.apache.iceberg.PartitionSpec;
import org.apache.iceberg.Schema;
import org.apache.iceberg.SortOrder;
import org.apache.iceberg.Table;
import org.apache.iceberg.catalog.Namespace;
import org.apache.iceberg.catalog.TableIdentifier;
import org.apache.iceberg.inmemory.InMemoryCatalog;
import org.apache.iceberg.types.Conversions;
import org.apache.iceberg.types.Types;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * What the governance catalog reads from Iceberg (2026-10-19), against a real in-memory Iceberg
 * catalog ({@link InMemoryCatalog} of iceberg-core 1.11: metadata, manifests and manifest lists
 * really written, in an in-memory FileIO): list, normalized types and Trino types, snapshot
 * history, statistics (file metrics, partition, sort, NDV from a statistics file),
 * and isolation by the tenant's namespace.
 */
class IcebergTableListingTest {

    static final Schema SCHEMA = new Schema(
            Types.NestedField.required(1, "id", Types.LongType.get()),
            Types.NestedField.optional(2, "region", Types.StringType.get(), "the region"),
            Types.NestedField.optional(3, "amount", Types.DecimalType.of(10, 2)),
            Types.NestedField.optional(4, "day", Types.DateType.get()),
            Types.NestedField.optional(5, "vu_a", Types.TimestampType.withZone()),
            Types.NestedField.optional(6, "tags", Types.ListType.ofOptional(7, Types.StringType.get())),
            Types.NestedField.optional(8, "address", Types.StructType.of(
                    Types.NestedField.optional(9, "ville", Types.StringType.get()),
                    Types.NestedField.optional(10, "cp", Types.IntegerType.get()))));

    InMemoryCatalog catalog;
    IcebergTableListing listing;
    Tenant tenant;
    Tenant other;

    @BeforeEach
    void catalog() {
        this.catalog = new InMemoryCatalog();
        this.catalog.initialize("graal", Map.of());
        this.listing = new IcebergTableListing(() -> this.catalog, () -> true);
        this.tenant = new Tenant();
        this.tenant.setId("energie-demo");
        this.other = new Tenant();
        this.other.setId("other");
        this.catalog.createNamespace(Namespace.of("t_energie_demo"));
        this.catalog.createNamespace(Namespace.of("t_other"));
    }

    Table sales() {
        PartitionSpec spec = PartitionSpec.builderFor(SCHEMA).identity("region").build();
        return this.catalog.buildTable(TableIdentifier.of("t_energie_demo", "ventes"), SCHEMA)
                .withPartitionSpec(spec)
                .withSortOrder(SortOrder.builderFor(SCHEMA).desc("amount").build())
                .withProperty("write.format.default", "parquet")
                .create();
    }

    static DataFile file(Table table, String path, String region, long rows, long nulls, String low, String high, int lowDay, int highDay) {
        Metrics metrics = new Metrics(rows,
                Map.of(1, 100L, 2, 50L),
                Map.of(1, rows, 2, rows),
                Map.of(1, 0L, 2, nulls),
                Map.of(),
                Map.of(2, Conversions.toByteBuffer(Types.StringType.get(), low), 3, Conversions.toByteBuffer(Types.DecimalType.of(10, 2), new BigDecimal("1.50")),
                        4, Conversions.toByteBuffer(Types.DateType.get(), lowDay)),
                Map.of(2, Conversions.toByteBuffer(Types.StringType.get(), high), 3, Conversions.toByteBuffer(Types.DecimalType.of(10, 2), new BigDecimal("99.90")),
                        4, Conversions.toByteBuffer(Types.DateType.get(), highDay)));
        return DataFiles.builder(table.spec())
                .withPath(path)
                .withFormat("PARQUET")
                .withPartitionPath("region=" + region)
                .withFileSizeInBytes(1000)
                .withRecordCount(rows)
                .withMetrics(metrics)
                .build();
    }

    @Test
    @DisplayName("list: normalized types (without field ids) and Trino types, documentation, position, properties, metadata file")
    void listsWithNormalizedTypes() {
        sales();
        List<EngineTable> tables = this.listing.listTables(this.tenant, 10).collectList().block(Duration.ofSeconds(30));
        assertThat(tables).hasSize(1);
        EngineTable t = tables.get(0);
        assertThat(t.namespace()).isEqualTo("t_energie_demo");
        assertThat(t.name()).isEqualTo("ventes");
        assertThat(t.format()).isEqualTo("parquet");
        assertThat(t.metadataLocation()).isNotBlank();
        assertThat(t.uuid()).as("what a rename keeps").isEqualTo(java.util.UUID.fromString(t.uuid()).toString());
        assertThat(t.properties()).containsEntry("write.format.default", "parquet");
        assertThat(t.columns()).extracting(EngineColumn::name).containsExactly("id", "region", "amount", "day", "vu_a", "tags", "address");
        assertThat(t.columns()).extracting(EngineColumn::type)
                .containsExactly("long", "string", "decimal(10,2)", "date", "timestamptz", "list<string>", "struct<ville: string, cp: int>");
        assertThat(t.columns()).extracting(EngineColumn::trinoType).containsExactly("bigint", "varchar", "decimal(10,2)", "date",
                "timestamp(6) with time zone", "array(varchar)", "row(\"ville\" varchar, \"cp\" integer)");
        assertThat(t.columns().get(0).required()).isTrue();
        assertThat(t.columns().get(1).doc()).isEqualTo("the region");
        assertThat(t.columns().get(2).position()).isEqualTo(2);
    }

    @Test
    @DisplayName("REST catalog answer: the table UUID and the field ids are read; an unreadable one has no columns")
    void identitiesFromARestAnswer() {
        tools.jackson.databind.JsonNode response = tools.jackson.databind.json.JsonMapper.shared().readTree("""
                {"graal-table-name": "ventes",
                 "metadata-location": "s3://bucket/ventes/metadata/00001.metadata.json",
                 "metadata": {"format-version": 2, "table-uuid": "9c12d441-03fe-4693-9a96-a0705ddf69c1",
                   "location": "s3://bucket/ventes", "current-schema-id": 1,
                   "schemas": [{"type": "struct", "schema-id": 1, "fields": [
                     {"id": 3, "name": "amount", "required": false, "type": "long"},
                     {"id": 7, "name": "region", "required": true, "type": "string"}]}],
                   "current-snapshot-id": -1, "properties": {}}}
                """);

        EngineTable table = IcebergTableListing.fromRestCatalog("t_energie_demo", response);

        assertThat(table.uuid()).isEqualTo("9c12d441-03fe-4693-9a96-a0705ddf69c1");
        assertThat(table.columns()).extracting(EngineColumn::fieldId).containsExactly(3, 7);
        EngineTable unreadable = IcebergTableListing.fromRestCatalog("t_energie_demo",
                tools.jackson.databind.node.JsonNodeFactory.instance.objectNode().put("graal-table-name", "broken"));
        assertThat(unreadable.name()).isEqualTo("broken");
        assertThat(unreadable.uuid()).isNull();
        assertThat(unreadable.columns()).isNull();
    }

    @Test
    @DisplayName("isolation: a tenant only sees its own namespace; namespace absent → empty; table absent → empty")
    void tenantNamespaceOnly() {
        sales();
        assertThat(this.listing.listTables(this.other, 10).collectList().block()).isEmpty();
        assertThat(this.listing.loadTable(this.other, "ventes").blockOptional()).isEmpty();
        assertThat(this.listing.snapshots(this.other, "ventes", 10).collectList().block()).isEmpty();
        assertThat(this.listing.statistics(this.other, "ventes").blockOptional()).isEmpty();
        Tenant nobody = new Tenant();
        nobody.setId("without-namespace");
        assertThat(this.listing.listTables(nobody, 10).collectList().block()).isEmpty();
        assertThat(this.listing.loadTable(this.tenant, "absent").blockOptional()).isEmpty();
        // bound: at most max tables
        this.catalog.createTable(TableIdentifier.of("t_energie_demo", "b"), SCHEMA);
        assertThat(this.listing.listTables(this.tenant, 1).collectList().block()).hasSize(1);
        // disabled: nothing
        assertThat(new IcebergTableListing(() -> this.catalog, () -> false).listTables(this.tenant, 10).collectList().block()).isEmpty();
    }

    @Test
    @DisplayName("history: snapshots from newest to oldest, parent, operation, summary, current")
    void snapshots() {
        Table table = sales();
        table.newAppend().appendFile(file(table, "mem://d/a.parquet", "nord", 10, 1, "Amiens", "Lille", 20000, 20010)).commit();
        table.newAppend().appendFile(file(table, "mem://d/b.parquet", "sud", 5, 0, "Marseille", "Toulon", 20005, 20020)).commit();
        List<TableSnapshot> snapshots = this.listing.snapshots(this.tenant, "ventes", 10).collectList().block();
        assertThat(snapshots).hasSize(2);
        TableSnapshot last = snapshots.get(0);
        assertThat(last.current()).isTrue();
        assertThat(last.operation()).isEqualTo("append");
        assertThat(last.parentId()).isEqualTo(snapshots.get(1).snapshotId());
        assertThat(last.summary().addedRecords()).isEqualTo(5L);
        assertThat(last.summary().totalRecords()).isEqualTo(15L);
        assertThat(last.summary().totalFiles()).isEqualTo(2L);
        assertThat(snapshots.get(1).current()).isFalse();
        assertThat(snapshots.get(1).parentId()).isNull();
        assertThat(this.listing.snapshots(this.tenant, "ventes", 1).collectList().block()).hasSize(1);
    }

    @Test
    @DisplayName("statistics: rows, files, size; partitioning and sort; per column nulls, min, max; NDV from a statistics file")
    void statistics() {
        Table table = sales();
        TableStatistics none = this.listing.statistics(this.tenant, "ventes").block();
        assertThat(none.recordCount()).isZero();
        assertThat(none.snapshotId()).isNull();

        table.newAppend().appendFile(file(table, "mem://d/a.parquet", "nord", 10, 1, "Amiens", "Lille", 20000, 20010)).commit();
        table.newAppend().appendFile(file(table, "mem://d/b.parquet", "sud", 5, 0, "Marseille", "Toulon", 20005, 20020)).commit();
        table.refresh();
        long snapshotId = table.currentSnapshot().snapshotId();
        table.updateStatistics().setStatistics(new GenericStatisticsFile(snapshotId, "mem://d/stats.puffin", 100L, 10L,
                List.of(new GenericBlobMetadata("apache-datasketches-theta-v1", snapshotId, 2L, List.of(2), Map.of("ndv", "7"))))).commit();

        TableStatistics stats = this.listing.statistics(this.tenant, "ventes").block();
        assertThat(stats.snapshotId()).isEqualTo(String.valueOf(snapshotId));
        assertThat(stats.recordCount()).isEqualTo(15L);
        assertThat(stats.fileCount()).isEqualTo(2L);
        assertThat(stats.totalSizeBytes()).isEqualTo(2000L);
        assertThat(stats.complete()).isTrue();
        assertThat(stats.filesScanned()).isEqualTo(2);
        assertThat(stats.partitionSpec()).containsExactly(new TableStatistics.PartitionField("region", "region", "identity"));
        assertThat(stats.sortOrder()).containsExactly(new TableStatistics.SortField("amount", "identity", "desc", "nulls-last"));
        TableStatistics.ColumnStatistics region = stats.columns().stream().filter(c -> c.name().equals("region")).findFirst().orElseThrow();
        assertThat(region.nullCount()).isEqualTo(1L);
        assertThat(region.valueCount()).isEqualTo(15L);
        assertThat(region.min()).isEqualTo("Amiens");
        assertThat(region.max()).isEqualTo("Toulon");
        assertThat(region.distinctCount()).isEqualTo(7L);
        TableStatistics.ColumnStatistics amount = stats.columns().stream().filter(c -> c.name().equals("amount")).findFirst().orElseThrow();
        assertThat(amount.min()).isEqualTo("1.50");
        assertThat(amount.max()).isEqualTo("99.90");
        TableStatistics.ColumnStatistics day = stats.columns().stream().filter(c -> c.name().equals("day")).findFirst().orElseThrow();
        assertThat(day.min()).isEqualTo(LocalDate.ofEpochDay(20000).toString());
        assertThat(day.max()).isEqualTo(LocalDate.ofEpochDay(20020).toString());

        // bound: a single file read → complete=false
        TableStatistics partial = IcebergTableListing.statistics(table, 1);
        assertThat(partial.complete()).isFalse();
        assertThat(partial.filesScanned()).isEqualTo(1);
    }

    @Test
    @DisplayName("cached statistics: same snapshot and same metadata → no reread; new snapshot, ANALYZE or another tenant → recomputed")
    void statisticsAreCachedPerSnapshot() {
        Table table = sales();
        table.newAppend().appendFile(file(table, "mem://d/a.parquet", "nord", 10, 1, "Amiens", "Lille", 20000, 20010)).commit();
        TableStatistics first = this.listing.statistics(this.tenant, "ventes").block();
        TableStatistics again = this.listing.statistics(this.tenant, "ventes").block();
        assertThat(again).as("the same snapshot is not reread").isSameAs(first);

        // new snapshot: recomputed
        table.newAppend().appendFile(file(table, "mem://d/b.parquet", "sud", 5, 0, "Marseille", "Toulon", 20005, 20020)).commit();
        TableStatistics second = this.listing.statistics(this.tenant, "ventes").block();
        assertThat(second).isNotSameAs(first);
        assertThat(second.recordCount()).isEqualTo(15L);

        // ANALYZE (statistics file) without a new snapshot: new metadata → recomputation, NDV seen
        table.refresh();
        long snapshotId = table.currentSnapshot().snapshotId();
        table.updateStatistics().setStatistics(new GenericStatisticsFile(snapshotId, "mem://d/stats.puffin", 100L, 10L,
                List.of(new GenericBlobMetadata("apache-datasketches-theta-v1", snapshotId, 2L, List.of(2), Map.of("ndv", "7"))))).commit();
        TableStatistics analyzed = this.listing.statistics(this.tenant, "ventes").block();
        assertThat(analyzed.snapshotId()).isEqualTo(second.snapshotId());
        assertThat(analyzed.columns().stream().filter(c -> c.name().equals("region")).findFirst().orElseThrow().distinctCount()).isEqualTo(7L);

        // the key carries the tenant: another tenant never reads a first one's entry
        assertThat(new IcebergTableListing.StatisticsKey("energie-demo", "ventes", 1L, "m", false))
                .isNotEqualTo(new IcebergTableListing.StatisticsKey("other", "ventes", 1L, "m", false));
        assertThat(this.listing.statistics(this.other, "ventes").blockOptional()).isEmpty();
    }

    @Test
    @DisplayName("types: all primitives of Iceberg 1.11 have a normalized form, and a Trino type when Trino has one")
    void types() {
        assertThat(IcebergTypes.normalize(Types.TimestampType.withoutZone())).isEqualTo("timestamp");
        assertThat(IcebergTypes.trino(Types.TimestampType.withoutZone())).isEqualTo("timestamp(6)");
        assertThat(IcebergTypes.normalize(Types.FixedType.ofLength(16))).isEqualTo("fixed[16]");
        assertThat(IcebergTypes.trino(Types.FixedType.ofLength(16))).isEqualTo("varbinary");
        assertThat(IcebergTypes.normalize(Types.MapType.ofOptional(1, 2, Types.StringType.get(), Types.LongType.get()))).isEqualTo("map<string, long>");
        assertThat(IcebergTypes.trino(Types.MapType.ofOptional(1, 2, Types.StringType.get(), Types.LongType.get()))).isEqualTo("map(varchar, bigint)");
        assertThat(IcebergTypes.trino(Types.UUIDType.get())).isEqualTo("uuid");
        assertThat(IcebergTypes.trino(Types.FloatType.get())).isEqualTo("real");
        assertThat(IcebergTypes.normalize(null)).isNull();
    }
}
