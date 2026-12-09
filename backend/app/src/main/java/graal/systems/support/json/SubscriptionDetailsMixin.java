package graal.systems.support.json;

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
import com.fasterxml.jackson.annotation.JsonTypeName;
import graal.systems.core.PaymentMethod;

@JsonTypeName("subscription")
public abstract class SubscriptionDetailsMixin {
    @JsonProperty("payment_method")
    private PaymentMethod paymentMethod;
    @JsonProperty("support_plan")
    private String supportPlan;
}
