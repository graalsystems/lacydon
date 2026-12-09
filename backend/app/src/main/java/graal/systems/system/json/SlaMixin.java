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

public abstract class SlaMixin {
    @JsonProperty("max_age_seconds")
    private Long maxAgeSeconds;
    @JsonProperty("slow_factor")
    private Double slowFactor;
    @JsonProperty("timeout_fraction")
    private Double timeoutFraction;
}
