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
public class PulsarOptions extends ManagedStreamOptions {
    private Map<String, String> conf;
    private String brokerInstanceType;
    private Integer numberBrokers = 1;
}
