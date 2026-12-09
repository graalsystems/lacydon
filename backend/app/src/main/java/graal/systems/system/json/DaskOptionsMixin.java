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

@JsonTypeName("dask")
public abstract class DaskOptionsMixin {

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
