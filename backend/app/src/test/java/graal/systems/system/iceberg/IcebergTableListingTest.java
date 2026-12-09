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
 * Ce que le catalogue de gouvernance lit d'Iceberg (2026-10-19), contre un vrai catalogue Iceberg en
 * mémoire ({@link InMemoryCatalog} d'iceberg-core 1.11 : métadonnées, manifestes et listes de manifestes
 * réellement écrits, dans un FileIO en mémoire) : liste, types normalisés et types Trino, historique des
 * instantanés, statistiques (métriques des fichiers, partition, tri, NDV d'un fichier de statistiques),
 * et le cloisonnement par namespace du locataire.
 */
class IcebergTableListingTest {

    static final Schema SCHEMA = new Schema(
            Types.NestedField.required(1, "id", Types.LongType.get()),
            Types.NestedField.optional(2, "region", Types.StringType.get(), "la région"),
            Types.NestedField.optional(3, "montant", Types.DecimalType.of(10, 2)),
            Types.NestedField.optional(4, "jour", Types.DateType.get()),
            Types.NestedField.optional(5, "vu_a", Types.TimestampType.withZone()),
            Types.NestedField.optional(6, "tags", Types.ListType.ofOptional(7, Types.StringType.get())),
            Types.NestedField.optional(8, "adresse", Types.StructType.of(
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
        this.other.setId("autre");
        this.catalog.createNamespace(Namespace.of("t_energie_demo"));
        this.catalog.createNamespace(Namespace.of("t_autre"));
    }

    Table ventes() {
        PartitionSpec spec = PartitionSpec.builderFor(SCHEMA).identity("region").build();
        return this.catalog.buildTable(TableIdentifier.of("t_energie_demo", "ventes"), SCHEMA)
                .withPartitionSpec(spec)
                .withSortOrder(SortOrder.builderFor(SCHEMA).desc("montant").build())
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
    @DisplayName("liste : types normalisés (sans les identifiants de champs) et types Trino, documentation, position, propriétés, fichier de métadonnées")
    void listsWithNormalizedTypes() {
        ventes();
        List<EngineTable> tables = this.listing.listTables(this.tenant, 10).collectList().block(Duration.ofSeconds(30));
        assertThat(tables).hasSize(1);
        EngineTable t = tables.get(0);
        assertThat(t.namespace()).isEqualTo("t_energie_demo");
        assertThat(t.name()).isEqualTo("ventes");
        assertThat(t.format()).isEqualTo("parquet");
        assertThat(t.metadataLocation()).isNotBlank();
        assertThat(t.properties()).containsEntry("write.format.default", "parquet");
        assertThat(t.columns()).extracting(EngineColumn::name).containsExactly("id", "region", "montant", "jour", "vu_a", "tags", "adresse");
        assertThat(t.columns()).extracting(EngineColumn::type)
                .containsExactly("long", "string", "decimal(10,2)", "date", "timestamptz", "list<string>", "struct<ville: string, cp: int>");
        assertThat(t.columns()).extracting(EngineColumn::trinoType).containsExactly("bigint", "varchar", "decimal(10,2)", "date",
                "timestamp(6) with time zone", "array(varchar)", "row(\"ville\" varchar, \"cp\" integer)");
        assertThat(t.columns().get(0).required()).isTrue();
        assertThat(t.columns().get(1).doc()).isEqualTo("la région");
        assertThat(t.columns().get(2).position()).isEqualTo(2);
    }

    @Test
    @DisplayName("cloisonnement : un locataire ne voit que son namespace ; namespace absent → vide ; table absente → vide")
    void tenantNamespaceOnly() {
        ventes();
        assertThat(this.listing.listTables(this.other, 10).collectList().block()).isEmpty();
        assertThat(this.listing.loadTable(this.other, "ventes").blockOptional()).isEmpty();
        assertThat(this.listing.snapshots(this.other, "ventes", 10).collectList().block()).isEmpty();
        assertThat(this.listing.statistics(this.other, "ventes").blockOptional()).isEmpty();
        Tenant nobody = new Tenant();
        nobody.setId("sans-namespace");
        assertThat(this.listing.listTables(nobody, 10).collectList().block()).isEmpty();
        assertThat(this.listing.loadTable(this.tenant, "absente").blockOptional()).isEmpty();
        // borne : au plus max tables
        this.catalog.createTable(TableIdentifier.of("t_energie_demo", "b"), SCHEMA);
        assertThat(this.listing.listTables(this.tenant, 1).collectList().block()).hasSize(1);
        // désactivé : rien
        assertThat(new IcebergTableListing(() -> this.catalog, () -> false).listTables(this.tenant, 10).collectList().block()).isEmpty();
    }

    @Test
    @DisplayName("historique : instantanés du plus récent au plus ancien, parent, opération, résumé, courant")
    void snapshots() {
        Table table = ventes();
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
    @DisplayName("statistiques : lignes, fichiers, taille ; partition et tri ; par colonne nulls, min, max ; NDV d'un fichier de statistiques")
    void statistics() {
        Table table = ventes();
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
        assertThat(stats.sortOrder()).containsExactly(new TableStatistics.SortField("montant", "identity", "desc", "nulls-last"));
        TableStatistics.ColumnStatistics region = stats.columns().stream().filter(c -> c.name().equals("region")).findFirst().orElseThrow();
        assertThat(region.nullCount()).isEqualTo(1L);
        assertThat(region.valueCount()).isEqualTo(15L);
        assertThat(region.min()).isEqualTo("Amiens");
        assertThat(region.max()).isEqualTo("Toulon");
        assertThat(region.distinctCount()).isEqualTo(7L);
        TableStatistics.ColumnStatistics montant = stats.columns().stream().filter(c -> c.name().equals("montant")).findFirst().orElseThrow();
        assertThat(montant.min()).isEqualTo("1.50");
        assertThat(montant.max()).isEqualTo("99.90");
        TableStatistics.ColumnStatistics jour = stats.columns().stream().filter(c -> c.name().equals("jour")).findFirst().orElseThrow();
        assertThat(jour.min()).isEqualTo(LocalDate.ofEpochDay(20000).toString());
        assertThat(jour.max()).isEqualTo(LocalDate.ofEpochDay(20020).toString());

        // borne : un seul fichier lu → complete=false
        TableStatistics partial = IcebergTableListing.statistics(table, 1);
        assertThat(partial.complete()).isFalse();
        assertThat(partial.filesScanned()).isEqualTo(1);
    }

    @Test
    @DisplayName("statistiques en cache : même instantané et mêmes métadonnées → aucune relecture ; nouvel instantané, ANALYZE ou autre locataire → recalcul")
    void statisticsAreCachedPerSnapshot() {
        Table table = ventes();
        table.newAppend().appendFile(file(table, "mem://d/a.parquet", "nord", 10, 1, "Amiens", "Lille", 20000, 20010)).commit();
        TableStatistics first = this.listing.statistics(this.tenant, "ventes").block();
        TableStatistics again = this.listing.statistics(this.tenant, "ventes").block();
        assertThat(again).as("le même instantané n'est pas relu").isSameAs(first);

        // nouvel instantané : recalculé
        table.newAppend().appendFile(file(table, "mem://d/b.parquet", "sud", 5, 0, "Marseille", "Toulon", 20005, 20020)).commit();
        TableStatistics second = this.listing.statistics(this.tenant, "ventes").block();
        assertThat(second).isNotSameAs(first);
        assertThat(second.recordCount()).isEqualTo(15L);

        // ANALYZE (fichier de statistiques) sans nouvel instantané : nouvelles métadonnées → recalcul, NDV vu
        table.refresh();
        long snapshotId = table.currentSnapshot().snapshotId();
        table.updateStatistics().setStatistics(new GenericStatisticsFile(snapshotId, "mem://d/stats.puffin", 100L, 10L,
                List.of(new GenericBlobMetadata("apache-datasketches-theta-v1", snapshotId, 2L, List.of(2), Map.of("ndv", "7"))))).commit();
        TableStatistics analyzed = this.listing.statistics(this.tenant, "ventes").block();
        assertThat(analyzed.snapshotId()).isEqualTo(second.snapshotId());
        assertThat(analyzed.columns().stream().filter(c -> c.name().equals("region")).findFirst().orElseThrow().distinctCount()).isEqualTo(7L);

        // la clé porte le locataire : un autre locataire ne lit jamais l'entrée d'un premier
        assertThat(new IcebergTableListing.StatisticsKey("energie-demo", "ventes", 1L, "m"))
                .isNotEqualTo(new IcebergTableListing.StatisticsKey("autre", "ventes", 1L, "m"));
        assertThat(this.listing.statistics(this.other, "ventes").blockOptional()).isEmpty();
    }

    @Test
    @DisplayName("types : tous les primitifs d'Iceberg 1.11 ont une forme normalisée, et un type Trino quand Trino en a un")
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
