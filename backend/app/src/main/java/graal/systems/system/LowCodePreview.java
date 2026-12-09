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
 * L'aperçu d'une étape d'un DAG low-code (F2.4, lot L07) : un run ÉPHÉMÈRE sur échantillon (les
 * ancêtres de l'étape + une tâche {@code preview}), dont le résultat ({@code GRAAL_PREVIEW}) est relu
 * à la fin du run. {@code status} : {@code pending}, {@code running}, {@code complete},
 * {@code failed}. {@code result} : {@code columns}, {@code rows}, {@code truncated}.
 */
@Data
public class LowCodePreview implements Serializable {
    private String id;
    private String jobId;
    private String projectId;
    private String taskId;
    private String runId;
    private String status;
    private Map<String, Object> result;
    private String error;
    private String owner;
    private Instant created;
    private Instant updated;
}
