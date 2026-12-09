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

@JsonTypeName("xgboost")
public abstract class XgboostOptionsMixin {

    @JsonProperty("module")
    private String module;
    @JsonProperty("number_replicas")
    private Integer numberReplicas;
    @JsonProperty("master_instance_type")
    private String masterInstanceType;
    @JsonProperty("worker_instance_type")
    private String workerInstanceType;

}
