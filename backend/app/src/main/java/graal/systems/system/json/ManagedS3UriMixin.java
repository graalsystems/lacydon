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
import com.fasterxml.jackson.annotation.JsonTypeName;

@JsonTypeName("managed")
public abstract class ManagedS3UriMixin {

    @JsonProperty("max_bucket")
    private long maxSize;
    @JsonProperty("max_size")
    private long maxObject;
    @JsonProperty("infrastructure_id")
    private String infrastructureId;
    @JsonProperty("access_key")
    private String accessKey;
    @JsonProperty("secret_key")
    private String secretKey;

    @JsonIgnore
    abstract boolean isNew();

}
