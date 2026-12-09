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
import com.fasterxml.jackson.annotation.JsonView;
import graal.systems.core.Details;
import graal.systems.core.Metadata;
import graal.systems.core.Views;

import java.time.Instant;


public abstract class PaymentMethodMixin {
    @JsonView(Views.Public.class)
    private Instant id;
    @JsonView(Views.Public.class)
    private Details details;
    @JsonView(Views.Internal.class)
    private Instant provider;
    @JsonView(Views.Internal.class)
    @JsonProperty("remote_payment_method_id")
    private String remotePaymentMethodId;
    @JsonView(Views.Public.class)
    private String status;
    @JsonView(Views.Public.class)
    private Boolean favorite;
    @JsonView(Views.Public.class)
    private Instant created;
    @JsonView(Views.Public.class)
    private Instant updated;
    @JsonView(Views.Internal.class)
    private Metadata metadata;
}
