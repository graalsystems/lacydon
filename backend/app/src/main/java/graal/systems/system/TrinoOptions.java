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
public class TrinoOptions extends ManagedDataWarehouseOptions {
    private String coordinatorInstanceType;
    private String workerInstanceType;
    private Map<String, String> conf;
    private Integer numberWorkers = 1;
    /** Moteur DÉDIÉ seulement : le catalogue {@code hive} en lecture seule (ADR 0106, lot H2c). */
    private HiveCatalog hiveCatalog;
}
