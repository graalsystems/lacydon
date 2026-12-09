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

/** Le corps de {@code POST /jobs/{jobId}/previews} (F2.4). */
@Data
public class LowCodePreviewRequest implements Serializable {
    /** L'étape du DAG à apercevoir (id de tâche). */
    private String task;
    /** Lignes, 1 à 500 (défaut 100). */
    private Integer limit;
    /** L'infrastructure du run ; absente : celle du dernier run du job. */
    private String infrastructureId;
}
