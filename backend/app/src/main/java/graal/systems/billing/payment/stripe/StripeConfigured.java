package graal.systems.billing.payment.stripe;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.type.AnnotatedTypeMetadata;

/**
 * Stripe is mounted when {@code graal.billing.stripe.secret-key} carries a value. Not
 * {@code @ConditionalOnProperty}: an environment variable that is PRESENT and empty wins over the default
 * (rule 7) and would pass as configured.
 */
public class StripeConfigured implements Condition {

    @Override
    public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
        String key = context.getEnvironment().getProperty("graal.billing.stripe.secret-key");
        return key != null && !key.isBlank() && !"<no value>".equals(key.trim());
    }
}
