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

@Data
public class Group implements Serializable {
    /**
     * The group id.
     */
    private String id;
    /**
     * The tenant id.
     */
    private String tenantId;
    /**
     * The group name.
     */
    private String name;
    /**
     * A description.
     */
    private String description;
    /**
     * Represent the instant of the creation of this group.
     */
    private Instant created;
    /**
     * Represent the instant when the group has been updated.
     */
    private Instant updated;
    /**
     * A raw bucket containing all the specific properties of the group.
     */
    private Metadata metadata;

    private boolean locked;

}
