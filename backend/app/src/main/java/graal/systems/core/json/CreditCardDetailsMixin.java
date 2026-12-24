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

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonTypeName;
import com.fasterxml.jackson.annotation.JsonView;
import graal.systems.core.Views;

@JsonTypeName("credit_card")
// PCI: a received "cvc" (the contract still declares it) is IGNORED, never kept or returned.
@JsonIgnoreProperties(value = {"cvc"}, allowSetters = false)
public abstract class CreditCardDetailsMixin {
    @JsonProperty("number")
    @JsonView(Views.Public.class)
    private String number;
    @JsonProperty("expiration_month")
    @JsonView(Views.Public.class)
    private String expirationMonth;
    @JsonProperty("expiration_year")
    @JsonView(Views.Public.class)
    private String expirationYear;
}
