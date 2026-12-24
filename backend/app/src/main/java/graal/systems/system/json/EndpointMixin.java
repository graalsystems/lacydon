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

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

public abstract class EndpointMixin {

    @JsonProperty("instance_type")
    private String instanceType;
    @JsonProperty("infrastructure_id")
    private String infrastructureId;
    @JsonProperty("device_id")
    private String deviceId;
    @JsonProperty("public_url")
    private String publicUrl;
    // F7.4 (ADR 0063), NON_EMPTY additions: absent from the JSON of an endpoint that does not carry them.
    @JsonProperty("model_id")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String modelId;
    @JsonProperty("model_version")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String modelVersion;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Integer replicas;

    @JsonIgnore
    abstract boolean isNew();

}
