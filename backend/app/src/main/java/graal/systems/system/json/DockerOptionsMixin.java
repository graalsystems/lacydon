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
     * Les noms JSON des options sont posés ICI, pas par une stratégie de nommage : sans cette ligne,
     * {@code init_steps} était ignoré à la lecture (mesuré sur dev le 2026-10-26 : job enregistré sans étape).
     */
    @JsonProperty("init_steps")
    private List<DockerInitStep> initSteps;
}
