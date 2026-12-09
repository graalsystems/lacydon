// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.json;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

@JsonInclude(JsonInclude.Include.NON_NULL)
public abstract class NotificationDeliveryMixin {
    @JsonProperty("source_kind")
    private String sourceKind;
    @JsonProperty("source_id")
    private String sourceId;
    @JsonProperty("run_id")
    private String runId;
    @JsonProperty("notification_id")
    private String notificationId;
    @JsonProperty("status_code")
    private Integer statusCode;
    @JsonProperty("duration_ms")
    private Long durationMs;
}
