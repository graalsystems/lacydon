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

/**
 * The contract names ({@code merged.yaml}, {@code RayOptions}): {@code package_name},
 * {@code module_name}… The old mixin named a field {@code module} that {@code RayOptions} does not have:
 * Jackson ignored it, the contract properties (unknown under their snake_case name) were
 * ignored too, and a ray job created through the API never had a module to run (D1, v1.1).
 */
@JsonTypeName("ray")
public abstract class RayOptionsMixin {

    @JsonProperty("package_name")
    private String packageName;
    @JsonProperty("module_name")
    private String moduleName;
    @JsonProperty("function_name")
    private String functionName;
    @JsonProperty("number_workers")
    private Integer numberWorkers;
    @JsonProperty("number_workers_max")
    private Integer numberWorkersMax;
    @JsonProperty("driver_instance_type")
    private String driverInstanceType;
    @JsonProperty("worker_instance_type")
    private String workerInstanceType;

}
