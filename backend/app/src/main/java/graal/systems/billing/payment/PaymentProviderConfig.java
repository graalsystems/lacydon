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
 * Les fournisseurs de paiement (ADR 0036) : le manuel, toujours ; Stripe, sous condition
 * ({@code stripe.StripeConfiguration}). Importée avec le stockage de la facturation
 * ({@code EngagementModule.BillingExtensionsJdbcBillingStorage}, drapeau
 * {@code graal.billing.jdbc-billing-storage.enabled}) : le fournisseur manuel écrit ses mandats en base.
 */
@Configuration
// BillingProperties ici aussi : le domaine de la facturation peut être coupé par son drapeau
// (graal.billing.domain.enabled) sans que ce stockage le soit. Un second enregistrement est sans effet.
@org.springframework.boot.context.properties.EnableConfigurationProperties(graal.systems.billing.domain.BillingProperties.class)
@ComponentScan(basePackageClasses = PaymentProviderConfig.class,
        excludeFilters = @ComponentScan.Filter(type = FilterType.CUSTOM, classes = TypeExcludeFilter.class))
public class PaymentProviderConfig {
}
