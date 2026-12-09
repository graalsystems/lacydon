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

@JsonTypeName("mxnet")
public abstract class MxnetOptionsMixin {

    @JsonProperty("module")
    private String module;
    @JsonProperty("number_replicas")
    private Integer numberReplicas;
    @JsonProperty("server_instance_type")
    private String serverInstanceType;
    @JsonProperty("worker_instance_type")
    private String workerInstanceType;
    @JsonProperty("scheduler_instance_type")
    private String schedulerInstanceType;

}
