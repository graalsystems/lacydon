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

import lombok.Data;

import java.math.BigDecimal;
import java.util.List;

@Data
public class Estimation {

    private List<Request> requests;

    private BigDecimal amount;

    private String currency;

}
