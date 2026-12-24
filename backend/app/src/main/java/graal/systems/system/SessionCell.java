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

/** A cell to execute in a session (ADR 0042 §5). */
@Data
public class SessionCell {
    /** The code (Python for the {@code python3} kernel). */
    private String code;
    /** Timeout, in seconds (default 60, at most 3600); beyond it, the cell is interrupted. */
    private Integer timeoutSeconds;
}
