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
public class FlinkOptions extends Options {
    private String file;
    private List<String> loggers;
    private List<String> libraries;
    private String mainClassName;
    private Library mainLibrary;
    private String jobManagerInstanceType;
    private String taskManagerInstanceType;
    private String numberTaskManagers;
    private Map<String, String> conf;
}
