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

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonTypeName;

@JsonTypeName("azure")
public abstract class AzureUriMixin {
    @JsonProperty("client_id")
    private String clientId;
    @JsonProperty("client_secret")
    private String clientSecret;
    @JsonProperty("subscription_id")
    private String subscriptionId;
    @JsonProperty("tenant_id")
    private String tenantId;
    // Addition of 2026-10-27 (Azure buckets): NON_EMPTY, absent from the JSON of a service principal bucket (ADR 0014).
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    @JsonProperty("account_key")
    private String accountKey;
}
