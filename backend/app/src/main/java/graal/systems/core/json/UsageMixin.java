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
import graal.systems.core.ProductType;

public abstract class UsageMixin {

    @JsonProperty("product_type")
    private ProductType productType;

    @JsonProperty("product_reference")
    private String productReference;
}
