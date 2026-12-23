package graal.systems.billing.payment.stripe;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code graal.billing.stripe.*} ← {@code GRAAL_STRIPE_SECRET_KEY}, {@code GRAAL_STRIPE_PUBLIC_KEY},
 * {@code GRAAL_STRIPE_WEBHOOK_SECRET}, {@code GRAAL_STRIPE_API_BASE}. Without a secret key (absent OR
 * empty, rule 7), Stripe is not mounted ({@link StripeConfigured}).
 */
@Data
@ConfigurationProperties("graal.billing.stripe")
public class StripeProperties {
    private String secretKey;
    private String publicKey;
    private String webhookSecret;
    /** The API root; a fake server in tests. */
    /**
     * {@code GRAAL_STRIPE_ALLOW_LIVE} (D9, 2026-11-15). FALSE by default, prod included: Stripe stays in TEST mode,
     * and graal-api REFUSES to start with an {@code sk_live_}/{@code rk_live_}/{@code pk_live_} key, or with a
     * secret key that is not a test key. True only by a written decision to go to production.
     */
    private boolean allowLive = false;
    private String apiBase = "https://api.stripe.com";
    /** The pinned API version: the fields read by the adapter are those of this version. */
    private String apiVersion = "2024-06-20";
    /** Timestamp tolerance of a webhook signature, in seconds (that of the Stripe libraries). */
    private long webhookTolerance = 300;
}
