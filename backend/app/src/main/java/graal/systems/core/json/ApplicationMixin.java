package graal.systems.core.json;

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

public abstract class ApplicationMixin {


    @JsonProperty("tenant_id")
    private String tenantId;
    @JsonProperty("user_id")
    private String userId;
    @JsonProperty("remote_application_id")
    private String remoteApplicationId;
    @JsonProperty("remote_application_secret")
    private String remoteApplicationSecret;

    @JsonIgnore
    abstract boolean isNew();

}
