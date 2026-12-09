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
import com.fasterxml.jackson.annotation.JsonProperty;

public abstract class EventMixin {

    @JsonProperty("object_id")
    private String objectId;
    @JsonProperty("object_type")
    private String objectType;
    @JsonProperty("tenant_id")
    private String tenantId;

    @JsonIgnore
    abstract boolean isNew();

}
