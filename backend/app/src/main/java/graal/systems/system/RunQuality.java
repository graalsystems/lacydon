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
 * Le rapport de contrôles qualité d'un run (F2.5, lot L07), tel que le run l'a imprimé
 * ({@code GRAAL_QUALITY_REPORT}) et relu par la plateforme à la fin du Job. {@code status} :
 * {@code passed}, {@code warning} ou {@code failed}.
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
