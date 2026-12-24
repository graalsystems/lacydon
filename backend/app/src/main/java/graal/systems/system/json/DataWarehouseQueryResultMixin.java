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

/** Shape of {@code DataWarehouseQueryResult} in the contract ({@code merged.yaml}): snake_case. */
public abstract class DataWarehouseQueryResultMixin {
    @JsonProperty("elapsed_ms")
    private long elapsedMs;
}
