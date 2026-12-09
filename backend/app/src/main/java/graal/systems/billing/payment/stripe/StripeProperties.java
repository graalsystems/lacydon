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
 * {@code GRAAL_STRIPE_WEBHOOK_SECRET}, {@code GRAAL_STRIPE_API_BASE}. Sans clé secrète (absente OU
 * vide, règle 7), Stripe n'est pas monté ({@link StripeConfigured}).
 */
@Data
@ConfigurationProperties("graal.billing.stripe")
public class StripeProperties {
    private String secretKey;
    private String publicKey;
    private String webhookSecret;
    /** La racine de l'API ; un faux serveur dans les tests. */
    /**
     * {@code GRAAL_STRIPE_ALLOW_LIVE} (D9, 2026-11-15). FAUX par défaut, prod comprise : Stripe reste en mode TEST,
     * et graal-api REFUSE de démarrer avec une clé {@code sk_live_}/{@code rk_live_}/{@code pk_live_}, ou avec une
     * clé secrète qui n'est pas une clé de test. Vrai seulement par décision écrite de passer en production.
     */
    private boolean allowLive = false;
    private String apiBase = "https://api.stripe.com";
    /** La version d'API épinglée : les champs lus par l'adaptateur sont ceux de cette version. */
    private String apiVersion = "2024-06-20";
    /** Tolérance d'horodatage d'une signature de webhook, en secondes (celle des bibliothèques Stripe). */
    private long webhookTolerance = 300;
}
