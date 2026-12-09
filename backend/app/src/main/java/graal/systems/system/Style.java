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
public class Style implements Serializable {
    /**
     * Represent the instant of the creation of this style.
     */
    private Instant created;
    /**
     * Represent the instant when the style has been updated.
     */
    private Instant updated;
    /**
     * A raw bucket containing all the specific properties of the style.
     */
    private Metadata metadata;
}
