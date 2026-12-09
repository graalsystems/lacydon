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

import lombok.Data;

import java.io.Serializable;
import java.time.Instant;

/**
 * An instance of a auditLog.
 */
@Data
public class AuditLog implements Serializable {

    private String type;

    private String ip;

    private User user;

    private Location location;
    /**
     * Represent the instant of the creation of this log.
     */
    private Instant created;
}
