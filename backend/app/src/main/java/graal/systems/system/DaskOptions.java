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

@Data
public class DaskOptions extends Options {
    private String file;
    private String packageName;
    private String moduleName;
    private String functionName;
    private Integer numberWorkers = 1;
    private Integer numberWorkersMax = 2;
    private String driverInstanceType; // unused?
    private String workerInstanceType;
}
