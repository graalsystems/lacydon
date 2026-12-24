package graal.systems.core.catalog;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonValue;

import java.time.Instant;
import java.util.List;
import java.util.Locale;

/**
 * One maintenance of a lake table (contract schema {@code TableMaintenance}, ADR 0135): what was asked, by whom,
 * where it stands, and the table measured before and after.
 */
@JsonInclude(JsonInclude.Include.NON_EMPTY)
public record TableMaintenance(String id,
                               List<Operation> operations,
                               @JsonProperty("retention_days") Integer retentionDays,
                               @JsonProperty("target_file_size_mb") Integer targetFileSizeMb,
                               State state,
                               @JsonProperty("requested_by") String requestedBy,
                               @JsonProperty("requested_at") Instant requestedAt,
                               @JsonProperty("started_at") Instant startedAt,
                               @JsonProperty("finished_at") Instant finishedAt,
                               @JsonProperty("duration_ms") Long durationMs,
                               @JsonProperty("waiting_for_engine") Boolean waitingForEngine,
                               Measure before,
                               Measure after,
                               String error) {

    /** The three table procedures of Trino, always run in this order: merge, then forget history, then clean. */
    public enum Operation {
        OPTIMIZE, EXPIRE_SNAPSHOTS, REMOVE_ORPHAN_FILES;

        @JsonValue
        public String value() {
            return name().toLowerCase(Locale.ROOT);
        }

        /** Destroys history or files: asks for the delete right, not only the edit one. */
        public boolean destructive() {
            return this != OPTIMIZE;
        }

        /** {@code null} for an unknown name. */
        public static Operation of(String value) {
            for (Operation operation : values()) {
                if (operation.value().equals(value)) {
                    return operation;
                }
            }
            return null;
        }
    }

    public enum State {
        QUEUED, RUNNING, SUCCEEDED, FAILED, CANCELLED;

        @JsonValue
        public String value() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /** What is asked; {@code null} retention or size: the default. The operations as text: the port validates them. */
    public record Request(List<String> operations, Integer retentionDays, Integer targetFileSizeMb) {
    }

    /** The current snapshot of the table (data files, their bytes) and the length of its history. */
    public record Measure(@JsonProperty("data_files") long dataFiles,
                          @JsonProperty("average_file_size_bytes") long averageFileSizeBytes,
                          @JsonProperty("total_size_bytes") long totalSizeBytes,
                          long snapshots) {

        public static Measure of(long dataFiles, long totalSizeBytes, long snapshots) {
            return new Measure(dataFiles, dataFiles == 0 ? 0 : totalSizeBytes / dataFiles, totalSizeBytes, snapshots);
        }
    }
}
