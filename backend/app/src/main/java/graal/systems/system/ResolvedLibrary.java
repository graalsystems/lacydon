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

import java.io.Serializable;

@Data
public class ResolvedLibrary implements Serializable {
    private Library library;
    private String name;
    /**
     * File library: the object key as confirmed by the platform's STORAGE (metadata read
     * in the tenant's library bucket), never the job's string. The only source of the STS scope (ADR 0101).
     */
    private String storageKey;
}
