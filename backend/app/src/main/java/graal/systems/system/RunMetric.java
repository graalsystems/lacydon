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

import lombok.Data;

import java.time.Instant;

@Data
public class RunMetric {

    private String runId;

    private String key;

    private Double value;

    private long step;

    private Long timestamp;
}
