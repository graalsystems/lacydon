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

/** Une cellule à exécuter dans une session (ADR 0042 §5). */
@Data
public class SessionCell {
    /** Le code (Python pour le noyau {@code python3}). */
    private String code;
    /** Délai, en secondes (défaut 60, au plus 3600) ; au-delà, la cellule est interrompue. */
    private Integer timeoutSeconds;
}
