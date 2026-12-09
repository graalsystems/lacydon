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

import java.util.Map;

@Data
public class StarburstOptions extends ManagedDataWarehouseOptions {
    private String licence;
    private String coordinatorInstanceType;
    private String workerInstanceType;
    private String databaseInstanceType;
    private String databaseType;
    private Map<String, String> conf;
    private Integer numberWorkers = 1;
}
