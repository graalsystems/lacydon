package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.Data;

import java.io.Serializable;
import java.time.Instant;
import java.util.Map;

/**
 * The quality check report of a run (F2.5, lot L07), as the run printed it
 * ({@code GRAAL_QUALITY_REPORT}) and as the platform read it back at the end of the Job. {@code status}:
 * {@code passed}, {@code warning} or {@code failed}.
 */
@Data
public class RunQuality implements Serializable {
    private String runId;
    private String jobId;
    private String projectId;
    private String status;
    private Map<String, Object> report;
    private Instant created;
}
