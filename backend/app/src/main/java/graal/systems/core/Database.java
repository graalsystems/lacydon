package graal.systems.core;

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

import graal.systems.core.Metadata;
import lombok.Data;

import java.time.Instant;

@Data
public class Database {
    private String id;
    private String name;
    private String description;
    private String technicalName;
    private Instant created;
    private Instant updated;
    private Metadata metadata;
}
