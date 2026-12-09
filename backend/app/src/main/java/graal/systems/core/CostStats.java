package graal.systems.core;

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

import javax.money.MonetaryAmount;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;

@Data
public class CostStats {
    private MonetaryAmount total;

    private String type; // project, job, label...
    private Map<String, BigDecimal> byType;

    private List<BigDecimal> budget;
    private List<BigDecimal> cumulative;
    private List<Instant> period;

    private List<BigDecimal> budgetLowerProjection;
    private List<BigDecimal> budgetUpperProjection;
    private List<Instant> projectionPeriod;
}
