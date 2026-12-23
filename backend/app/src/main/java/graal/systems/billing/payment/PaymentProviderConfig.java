package graal.systems.billing.payment;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.springframework.boot.context.TypeExcludeFilter;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.FilterType;

/**
 * The payment providers (ADR 0036): the manual one, always; Stripe, conditionally
 * ({@code stripe.StripeConfiguration}). Imported with the billing storage
 * ({@code EngagementModule.BillingExtensionsJdbcBillingStorage}, flag
 * {@code graal.billing.jdbc-billing-storage.enabled}): the manual provider writes its mandates to the database.
 */
@Configuration
// BillingProperties here too: the billing domain can be turned off by its flag
// (graal.billing.domain.enabled) without this storage being turned off. A second registration has no effect.
@org.springframework.boot.context.properties.EnableConfigurationProperties(graal.systems.billing.domain.BillingProperties.class)
@ComponentScan(basePackageClasses = PaymentProviderConfig.class,
        excludeFilters = @ComponentScan.Filter(type = FilterType.CUSTOM, classes = TypeExcludeFilter.class))
public class PaymentProviderConfig {
}
