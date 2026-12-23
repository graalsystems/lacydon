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
package graal.systems.system.json;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonTypeName;
import graal.systems.system.DockerInitStep;

import java.util.List;

@JsonTypeName("docker")
public abstract class DockerOptionsMixin {

    /**
     * The JSON names of the options are set HERE, not by a naming strategy: without this line,
     * {@code init_steps} was ignored on read (measured on dev on 2026-10-26: job saved without steps).
     */
    @JsonProperty("init_steps")
    private List<DockerInitStep> initSteps;
}
