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

@JsonTypeName("tensorflow")
public abstract class TensorflowOptionsMixin {

    @JsonProperty("module")
    private String module;
    @JsonProperty("number_replicas")
    private Integer numberReplicas;
    @JsonProperty("replica_instance_type")
    private String replicaInstanceType;

}
