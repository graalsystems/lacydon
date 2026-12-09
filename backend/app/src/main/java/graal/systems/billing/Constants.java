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

import org.javamoney.moneta.Money;

import javax.money.MonetaryContext;
import java.math.BigDecimal;

public interface Constants {
    String SUCCEEDED = "succeeded";
    String PENDING = "pending";
    String FAILED = "failed";

    int MINUTES_IN_MONTH = (30 * 24 * 60);

    String DEFAULT_CURRENCY = "EUR";

    MonetaryContext DEFAULT_MONETARY_CONTEXT = Money.DEFAULT_MONETARY_CONTEXT;

    BigDecimal DEFAULT_VAT_PERCENTAGE = BigDecimal.valueOf(0.2);

    int DAYS_UNTIL_DUE = 30;

    String NOTICE = "In case of late payment, GraalSystems may apply a penalty until full payment of the invoice at a rate of 1.5% per month. A compensation fee of 40 euros may also apply for recovery costs.";
}
