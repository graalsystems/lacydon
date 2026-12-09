package graal.systems.network;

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
public class ServiceProviderIpRange {
    // ex aws, hetzner...
    private String service;
    // ex eu-west-3
    private String region;
    // Ip range, ex 176.20.30.10/20
    private String prefix;
}
