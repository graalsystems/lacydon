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
public class PytorchOptions extends Options {
    private String module;
    private Integer numberReplicas = 2;
    private String masterInstanceType;
    private String workerInstanceType;

}
