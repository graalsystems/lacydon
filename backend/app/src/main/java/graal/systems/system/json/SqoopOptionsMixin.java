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

@JsonTypeName("apachesqoop")
public abstract class SqoopOptionsMixin {

    @JsonProperty("password_env")
    private String passwordEnv;

    @JsonProperty("connection_id")
    private String connectionId;

    @JsonProperty("number_executors")
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY)
    private Integer numberExecutors;

    @JsonProperty("executor_instance_type")
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY)
    private String executorInstanceType;
}
