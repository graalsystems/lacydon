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
import com.fasterxml.jackson.annotation.JsonView;
import graal.systems.core.Metadata;
import graal.systems.core.ProductType;
import graal.systems.core.Views;

import javax.money.MonetaryAmount;
import java.math.BigDecimal;

public abstract class InvoiceItemMixin {

    @JsonView(Views.Public.class)
    private String id;
    @JsonView(Views.Public.class)
    private MonetaryAmount total;
    @JsonView(Views.Public.class)
    private MonetaryAmount price;
    @JsonView(Views.Public.class)
    @JsonProperty("product_type")
    private ProductType productType;
    @JsonView(Views.Public.class)
    @JsonProperty("product_reference")
    private String productReference;
    @JsonView(Views.Public.class)
    private BigDecimal quantity;
    @JsonView(Views.Internal.class)
    private Metadata metadata;
    @JsonIgnore
    abstract boolean isNew();
}
