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
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.annotation.JsonTypeName;

@JsonTypeName("trino")
public abstract class TrinoOptionsMixin {
    @JsonProperty("number_workers")
    private String numberWorkers;
    @JsonProperty("coordinator_instance_type")
    private String coordinatorInstanceType;
    @JsonProperty("worker_instance_type")
    private String workerInstanceType;
    @JsonProperty("hive_catalog")
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY)
    private graal.systems.system.HiveCatalog hiveCatalog;
}
