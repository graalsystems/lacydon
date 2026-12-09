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

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonTypeName;

@JsonTypeName("lowcode")
public abstract class LowCodeOptionsMixin {

    @JsonProperty("executor_instance_type")
    private String executorInstanceType;
    @JsonProperty("number_executors")
    private Integer numberExecutors;

}
