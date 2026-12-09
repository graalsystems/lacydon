package graal.systems.support;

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

@Data
public class Action implements Serializable {

    private String comment;

    private String type;
    /**
     * A raw bucket containing all the specific properties of the action.
     */
    private Metadata metadata;
}
