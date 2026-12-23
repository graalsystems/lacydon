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
import com.fasterxml.jackson.annotation.JsonTypeInfo;

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "type")
public abstract class OptionsMixin {
    @JsonProperty("docker_image")
    private String dockerImage;
    @JsonProperty("instance_type")
    private String instanceType;
    /** Lot L1 (ADR 0083 §2): ids of the project's data connections opened to the run's egress. */
    @JsonProperty("connections")
    private java.util.List<String> connections;
    /** ADR 0109: the project connections bound to the job (role, prefix of the run variables). Absent: omitted. */
    @JsonProperty("connection_bindings")
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY)
    private java.util.List<graal.systems.system.ConnectionBinding> connectionBindings;
}
