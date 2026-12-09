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

public abstract class DataWarehouseMixin {

    @JsonProperty("instance_type")
    private String instanceType;
    @JsonProperty("infrastructure_id")
    private String infrastructureId;
    @JsonProperty("identity_id")
    private String identityId;
    @JsonProperty("public_url")
    private String publicUrl;
    /** ADR 0108 : additif, absent quand il n'y a pas de connexion de la plateforme. */
    @JsonProperty(value = "connection_id", access = JsonProperty.Access.READ_ONLY)
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY)
    private String connectionId;

    @JsonIgnore
    abstract boolean isNew();

}
