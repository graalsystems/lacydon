package graal.systems.meta;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.time.Instant;

/**
 * Le compte rendu d'une synchronisation du catalogue de gouvernance avec le catalogue technique
 * (schéma {@code CatalogSynchronization} du contrat).
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record CatalogSynchronization(String layer, String status, String trigger, Instant started, Instant finished,
                                     @JsonProperty("tables_seen") int tablesSeen,
                                     @JsonProperty("tables_created") int tablesCreated,
                                     @JsonProperty("tables_updated") int tablesUpdated,
                                     @JsonProperty("tables_unchanged") int tablesUnchanged,
                                     @JsonProperty("tables_dropped") int tablesDropped,
                                     @JsonProperty("fields_dropped") int fieldsDropped,
                                     boolean truncated, String error) {

    public static final String NEVER = "never";
    public static final String RUNNING = "running";
    public static final String QUEUED = "queued";
    public static final String COMPLETED = "completed";
    public static final String FAILED = "failed";
    public static final String DISABLED = "disabled";

    public static final String MANUAL = "manual";
    public static final String SCHEDULE = "schedule";
    public static final String RUN = "run";
    public static final String EVENT = "event";

    public static CatalogSynchronization of(String layer, String status, String trigger) {
        return new CatalogSynchronization(layer, status, trigger, null, null, 0, 0, 0, 0, 0, 0, false, null);
    }
}
