package graal.systems.system.json;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonTypeName;

@JsonTypeName("beam")
public abstract class BeamOptionsMixin {

    @JsonProperty("job_manager_instance_type")
    private String jobManagerInstanceType;
    @JsonProperty("task_manager_instance_type")
    private String taskManagerInstanceType;
    @JsonProperty("number_task_managers")
    private Integer numberTaskManagers;
}
