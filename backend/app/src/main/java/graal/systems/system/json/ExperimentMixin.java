package graal.systems.system.json;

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

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonView;
import graal.systems.system.Options;
import graal.systems.system.Schedule;
import graal.systems.core.Metadata;
import graal.systems.core.Views;

import java.time.Instant;

public abstract class ExperimentMixin {
    @JsonProperty("project_id")
    private String projectId;

    @JsonIgnore
    abstract boolean isNew();

}
