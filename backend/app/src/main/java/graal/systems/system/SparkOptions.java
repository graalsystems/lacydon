package graal.systems.system;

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

import lombok.Data;

import java.util.List;
import java.util.Map;

@Data
public class SparkOptions extends Options {
    private List<String> loggers;
    private List<String> libraries;
    private Map<String, String> conf;
    private String mainClassName;
    private Library mainLibrary;
    private List<Library> pyFiles;
    private String driverInstanceType;
    private String executorInstanceType;
    private Integer numberExecutors = 1;
}
