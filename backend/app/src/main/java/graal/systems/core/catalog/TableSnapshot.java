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

/** Un instantané Iceberg d'une table (schéma {@code TableSnapshot} du contrat). Les identifiants 64 bits en texte. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record TableSnapshot(@JsonProperty("snapshot_id") String snapshotId,
                            @JsonProperty("parent_id") String parentId,
                            @JsonProperty("committed_at") Instant committedAt,
                            String operation,
                            boolean current,
                            @JsonProperty("schema_id") Integer schemaId,
                            Summary summary) {

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Summary(@JsonProperty("added_records") Long addedRecords,
                          @JsonProperty("deleted_records") Long deletedRecords,
                          @JsonProperty("total_records") Long totalRecords,
                          @JsonProperty("added_files") Long addedFiles,
                          @JsonProperty("deleted_files") Long deletedFiles,
                          @JsonProperty("total_files") Long totalFiles,
                          @JsonProperty("added_size_bytes") Long addedSizeBytes,
                          @JsonProperty("removed_size_bytes") Long removedSizeBytes,
                          @JsonProperty("total_size_bytes") Long totalSizeBytes) {
    }
}
