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

@JsonTypeName("starburst")
public abstract class StarburstOptionsMixin {
    @JsonProperty("number_workers")
    private String numberWorkers;
    @JsonProperty("coordinator_instance_type")
    private String coordinatorInstanceType;
    @JsonProperty("worker_instance_type")
    private String workerInstanceType;
    @JsonProperty("database_instance_type")
    private String databaseInstanceType;
    @JsonProperty("database_type")
    private String databaseType;
}
