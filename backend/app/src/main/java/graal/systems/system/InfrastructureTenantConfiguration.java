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

import graal.systems.core.Metadata;
import lombok.Data;

import java.io.Serializable;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

@Data
public class InfrastructureTenantConfiguration implements Serializable {
    /**
     * A incremental unique identifier.
     */
    private String id;
    /**
     * The infrastructure identifier.
     */
    private String infrastructureId;
    /**
     * The tenant identifier.
     */
    private String tenantId;

    private Map<String, String> peeringOptions = new HashMap<>();

    /**
     * Represent the instant of the creation of this configuration.
     */
    private Instant created;
    /**
     * Represent the instant when the configuration has been updated.
     */
    private Instant updated;

    /**
     * A raw bucket containing all the specific properties of the configuration.
     */
    private Metadata metadata;
}
