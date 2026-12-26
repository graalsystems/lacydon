// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.json;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.time.Instant;
import java.util.List;

/**
 * The JSON of a trigger (contract, {@code Trigger} schema, 2026-10-10), in snake_case. The secret
 * of a webhook is only returned at creation and rotation ({@code NON_EMPTY}: absent elsewhere),
 * and is never set through the body.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public abstract class TriggerMixin {

    @JsonProperty(value = "project_id", access = JsonProperty.Access.READ_ONLY)
    private String projectId;
    @JsonProperty("target_kind")
    private String targetKind;
    @JsonProperty("target_id")
    private String targetId;
    @JsonProperty("infrastructure_id")
    private String infrastructureId;
    @JsonProperty("device_id")
    private String deviceId;
    @JsonProperty("source_kind")
    private String sourceKind;
    @JsonProperty("source_id")
    private String sourceId;
    @JsonProperty("statuses")
    private List<String> statuses;
    @JsonProperty(value = "secret", access = JsonProperty.Access.READ_ONLY)
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String secret;
    @JsonProperty(value = "hook_url", access = JsonProperty.Access.READ_ONLY)
    private String hookUrl;
    @JsonIgnore
    private boolean baselined;
    @JsonIgnore
    private boolean baselinedAll;
    @JsonProperty(value = "owner", access = JsonProperty.Access.READ_ONLY)
    private String owner;
    @JsonProperty(value = "created", access = JsonProperty.Access.READ_ONLY)
    private Instant created;
    @JsonProperty(value = "updated", access = JsonProperty.Access.READ_ONLY)
    private Instant updated;
    @JsonProperty(value = "last_fired_at", access = JsonProperty.Access.READ_ONLY)
    private Instant lastFiredAt;
}
