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

/** Fait échouer le run du workflow avec {@code message} (2026-10-19). Jamais reprise. */
@Data
public class ErrorTask extends Task {
    private String message;
}
