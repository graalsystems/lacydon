package graal.systems.billing.json;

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
import graal.systems.core.ProductType;

import javax.money.MonetaryAmount;

public abstract class PriceMixin {

    @JsonProperty("product_reference")
    private String productReference;
    @JsonProperty("product_type")
    private ProductType productType;

    private MonetaryAmount amount;

    @JsonIgnore
    abstract boolean isNew();
}
