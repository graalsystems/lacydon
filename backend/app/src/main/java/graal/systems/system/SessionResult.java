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

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Le résultat d'une cellule (ADR 0042 §5) : les sorties au format nbformat (stream, execute_result, display_data, error). */
@Data
public class SessionResult {
    /** {@code ok}, {@code error}, {@code timeout}, {@code dead}. */
    private String status;
    private Integer executionCount;
    private List<Map<String, Object>> outputs = new ArrayList<>();
    private Long durationMs;
    /** Pour une exécution de DAG : le code généré par le moteur low-code et exécuté. */
    private String code;
}
