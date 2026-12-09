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
import graal.systems.system.Capacity;

import java.util.List;

public abstract class TargetInfoMixin {

    @JsonProperty("total_nodes")
    private Capacity totalNodes;
    @JsonProperty("total_cpus")
    private Capacity totalCpus;
    @JsonProperty("total_memory")
    private Capacity totalMemory;
    @JsonProperty("availability_zones")
    private List<String> availabilityZones;

}
