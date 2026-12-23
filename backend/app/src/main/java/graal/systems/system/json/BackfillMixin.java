// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.json;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.time.Instant;

/** The JSON of a backfill (contract, {@code Backfill} schema), in snake_case like the rest. */
public abstract class BackfillMixin {

    @JsonProperty(value = "kind", access = JsonProperty.Access.READ_ONLY)
    private String kind;
    @JsonProperty(value = "target_id", access = JsonProperty.Access.READ_ONLY)
    private String targetId;
    @JsonProperty("start")
    private Instant start;
    @JsonProperty("end")
    private Instant end;
    @JsonProperty("infrastructure_id")
    private String infrastructureId;
    @JsonProperty("device_id")
    private String deviceId;
    @JsonProperty("max_parallel")
    private Integer maxParallel;
    @JsonProperty(value = "status", access = JsonProperty.Access.READ_ONLY)
    private String status;
    @JsonProperty(value = "created_by", access = JsonProperty.Access.READ_ONLY)
    private String createdBy;
}
