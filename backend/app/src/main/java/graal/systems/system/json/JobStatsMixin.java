package graal.systems.system.json;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.fasterxml.jackson.annotation.JsonProperty;

import java.time.Instant;

public abstract class JobStatsMixin {

    @JsonProperty("total")
    private long totalRuns;

    @JsonProperty("completed")
    private long completedRuns;

    @JsonProperty("failed")
    private long failedRuns;

    @JsonProperty("unknown")
    private long unknownRuns;

    @JsonProperty("running")
    private long runningRuns;

    @JsonProperty("window_days")
    private Integer windowDays;

    @JsonProperty("finished")
    private Long finishedRuns;

    @JsonProperty("duration_p50_seconds")
    private Double durationP50Seconds;

    @JsonProperty("duration_p95_seconds")
    private Double durationP95Seconds;

    @JsonProperty("failure_rate")
    private Double failureRate;

    @JsonProperty("last_success_at")
    private Instant lastSuccessAt;

}
