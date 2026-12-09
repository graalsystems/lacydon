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
import com.fasterxml.jackson.annotation.JsonUnwrapped;

import javax.money.MonetaryAmount;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

public abstract class CostStatsMixin {

    @JsonUnwrapped
    private MonetaryAmount total;

    @JsonProperty("by_type")
    private String byType;

    @JsonProperty("budget_lower_projection")
    private List<Double> budgetLowerProjection;

    @JsonProperty("budget_upper_projection")
    private List<Double> budgetUpperProjection;

    @JsonProperty("projection_period")
    private List<Instant> projectionPeriod;
}
