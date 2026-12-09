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

import graal.systems.core.Metadata;
import lombok.Data;

import java.io.Serializable;
import java.time.Instant;

@Data
public class Event implements Serializable {
    /**
     * A incremental unique identifier.
     */
    private String id;
    /**
     * The tenantId.
     */
    private String tenantId;
    /**
     * The event type.
     */
    private String type;
    /**
     * The event name.
     */
    private String message;
    /**
     * The objectType.
     */
    private String objectType;
    /**
     * The objectId.
     */
    private String objectId;
    /**
     * Represent the instant of the creation of this event.
     */
    private Instant at;
    /**
     * A raw bucket containing all the specific properties of the event.
     */
    private Metadata metadata;

}
