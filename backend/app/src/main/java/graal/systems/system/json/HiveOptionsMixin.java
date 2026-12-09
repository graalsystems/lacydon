package graal.systems.system.json;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.fasterxml.jackson.annotation.JsonTypeName;

@JsonTypeName("hive")
public abstract class HiveOptionsMixin {

    @com.fasterxml.jackson.annotation.JsonProperty("number_executors")
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY)
    private Integer numberExecutors;

    @com.fasterxml.jackson.annotation.JsonProperty("executor_instance_type")
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY)
    private String executorInstanceType;
}
