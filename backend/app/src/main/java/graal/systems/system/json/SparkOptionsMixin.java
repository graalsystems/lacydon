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
import graal.systems.system.Library;

import java.util.List;

@JsonTypeName("spark")
public abstract class SparkOptionsMixin {

    @JsonProperty("main_class_name")
    private String mainClassName;
    @JsonProperty("main_library")
    private Library mainLibrary;
    @JsonProperty("driver_instance_type")
    private String driverInstanceType;
    @JsonProperty("executor_instance_type")
    private String executorInstanceType;
    @JsonProperty("py_files")
    private List<Library> pyFiles;
    @JsonProperty("number_executors")
    private Integer numberExecutors;

}
