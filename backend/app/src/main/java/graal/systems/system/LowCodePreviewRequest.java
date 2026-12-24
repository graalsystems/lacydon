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

/** The body of {@code POST /jobs/{jobId}/previews} (F2.4). */
@Data
public class LowCodePreviewRequest implements Serializable {
    /** The DAG step to preview (task id). */
    private String task;
    /** Rows, 1 to 500 (default 100). */
    private Integer limit;
    /** The run's infrastructure; absent: that of the job's last run. */
    private String infrastructureId;
}
