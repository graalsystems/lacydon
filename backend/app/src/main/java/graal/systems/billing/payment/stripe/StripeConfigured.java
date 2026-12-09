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
 * Stripe est monté quand {@code graal.billing.stripe.secret-key} porte une valeur. Pas
 * {@code @ConditionalOnProperty} : une variable d'environnement PRÉSENTE et vide gagne sur le défaut
 * (règle 7) et passerait pour configurée.
 */
public class StripeConfigured implements Condition {

    @Override
    public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
        String key = context.getEnvironment().getProperty("graal.billing.stripe.secret-key");
        return key != null && !key.isBlank() && !"<no value>".equals(key.trim());
    }
}
