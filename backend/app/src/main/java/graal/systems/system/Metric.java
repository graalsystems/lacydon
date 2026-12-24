package graal.systems.system;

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

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;

/**
 * A point of a usage series (ADR 0053).
 *
 * <p>{@code resolution} (additive addition of 2026-10-19): absent when the point averages fine
 * samples (one per sampler step), {@value #HOUR} when it comes from the hourly rollup kept
 * beyond {@code graal.usage.retention.fine}. {@code NON_NULL}: an entirely fine series
 * is written byte for byte as before (ADR 0014).</p>
 */
@Data
@AllArgsConstructor
@NoArgsConstructor
public class Metric {

    /** The point comes from the hourly rollup ({@code s_system.resource_usage_hourly}). */
    public static final String HOUR = "hour";

    private Instant at;
    private double value;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String resolution;

    public Metric(Instant at, double value) {
        this(at, value, null);
    }
}
