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

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonTypeName;
import com.fasterxml.jackson.annotation.JsonView;
import graal.systems.core.Views;

@JsonTypeName("paypal")
public abstract class PaypalDetailsMixin {

    @JsonProperty("payer_email")
    @JsonView(Views.Public.class)
    private String payerEmail;
    @JsonProperty("payer_id")
    @JsonView(Views.Public.class)
    private String payerId;
}
