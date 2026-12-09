package graal.systems.billing;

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

import graal.systems.core.ProductType;
import lombok.Data;

import java.math.BigDecimal;

@Data
public class Request {

    private String name;

    private BigDecimal quantity;

    private ProductType productType;

    private String productReference;


    private BigDecimal amount;

    private String currency;
}
