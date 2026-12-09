package graal.systems.iam.json;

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

public abstract class IdentityProviderMixin {

    @JsonProperty(value = "client_secret", access = JsonProperty.Access.WRITE_ONLY)
    private String clientSecret;

    @JsonProperty("client_id")
    private String clientId;

}
