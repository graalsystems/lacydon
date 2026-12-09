package graal.systems.core.catalog;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.time.Instant;
import java.util.List;

/** Les statistiques d'une table d'après ses métadonnées Iceberg (schéma {@code TableStatistics} du contrat). */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record TableStatistics(@JsonProperty("snapshot_id") String snapshotId,
                              @JsonProperty("record_count") Long recordCount,
                              @JsonProperty("file_count") Long fileCount,
                              @JsonProperty("delete_file_count") Long deleteFileCount,
                              @JsonProperty("total_size_bytes") Long totalSizeBytes,
                              @JsonProperty("partition_spec") List<PartitionField> partitionSpec,
                              @JsonProperty("sort_order") List<SortField> sortOrder,
                              List<ColumnStatistics> columns,
                              @JsonProperty("files_scanned") long filesScanned,
                              boolean complete,
                              @JsonProperty("computed_at") Instant computedAt) {

    /**
     * Les mêmes statistiques SANS les bornes des colonnes (revue de sécurité du 2026-10-20) : le min et le
     * max réels sont des VALEURS de la table ; ils ne sortent que pour qui pourrait lire ses lignes (le droit
     * de l'aperçu). Les compteurs restent. Champs optionnels du contrat, absents du JSON quand nuls.
     */
    public TableStatistics withoutBounds() {
        List<ColumnStatistics> redacted = this.columns == null ? null : this.columns.stream()
                .map(c -> new ColumnStatistics(c.name(), c.fieldId(), c.valueCount(), c.nullCount(), c.nanCount(), c.distinctCount(),
                        null, null, c.sizeBytes()))
                .toList();
        return new TableStatistics(this.snapshotId, this.recordCount, this.fileCount, this.deleteFileCount, this.totalSizeBytes,
                this.partitionSpec, this.sortOrder, redacted, this.filesScanned, this.complete, this.computedAt);
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record PartitionField(String name, @JsonProperty("source_column") String sourceColumn, String transform) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record SortField(@JsonProperty("source_column") String sourceColumn, String transform, String direction,
                            @JsonProperty("null_order") String nullOrder) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ColumnStatistics(String name,
                                   @JsonProperty("field_id") int fieldId,
                                   @JsonProperty("value_count") Long valueCount,
                                   @JsonProperty("null_count") Long nullCount,
                                   @JsonProperty("nan_count") Long nanCount,
                                   @JsonProperty("distinct_count") Long distinctCount,
                                   String min,
                                   String max,
                                   @JsonProperty("size_bytes") Long sizeBytes) {
    }
}
