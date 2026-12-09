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

import graal.systems.core.ByteCapacity;
import lombok.Data;

import java.util.List;

@Data
public class TargetInfo {
    private Capacity totalNodes;
    private Capacity totalCpus;
    private ByteCapacity totalMemory;
    private List<String> availabilityZones;
}
