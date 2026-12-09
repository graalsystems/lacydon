package graal.systems.billing.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.billing.Invoice;
import graal.systems.billing.MandateEvidence;
import graal.systems.billing.PaymentEvent;
import graal.systems.billing.PaymentProviderConfiguration;
import graal.systems.billing.PaymentSetup;
import graal.systems.billing.Subscription;
import graal.systems.billing.Transaction;
import graal.systems.core.PaymentMethod;
import graal.systems.core.Tenant;
import reactor.core.publisher.Mono;

/**
 * Le port « fournisseur de paiement » (ADR 0036, lot L01 du 2026-10-10). Il remplace les deux ports
 * {@code RemotePaymentMethodRepositoryAdapter} et {@code RemoteTransactionRepositoryAdapter}, qui
 * n'avaient plus d'adaptateur depuis le retrait de Stripe (C6) et répondaient 501.
 *
 * <p>Deux adaptateurs : {@value #MANUAL}, toujours présent, sans service externe (mandat SEPA
 * déclaré et enregistré, virement avec le numéro de facture pour référence) ; {@value #STRIPE},
 * seulement quand {@code GRAAL_STRIPE_SECRET_KEY} est posée. Le domaine choisit
 * ({@code PaymentProviders}) : un moyen de paiement reste chez le fournisseur qui l'a enregistré.</p>
 */
public interface PaymentProviderAdapter {

    String MANUAL = "manual";
    String STRIPE = "stripe";

    /** {@value #MANUAL} ou {@value #STRIPE} : la valeur écrite dans {@code payment_method.provider}. */
    String name();

    /** Ce que la console doit savoir pour proposer un moyen de paiement. */
    Mono<PaymentProviderConfiguration> configuration(Tenant tenant);

    /**
     * Prépare l'enregistrement d'un moyen de paiement. {@code subscription} peut être nulle (un
     * locataire sans abonnement) : elle sert au fournisseur qui doit connaître son client.
     */
    Mono<PaymentSetup> createSetup(Tenant tenant, Subscription subscription);

    /**
     * Vérifie et complète un moyen de paiement AVANT qu'il soit enregistré : le fournisseur le
     * reconnaît (mandat signé, moyen de paiement Stripe du client du locataire), masque ce qui doit
     * l'être, pose {@code provider} et {@code status}. Refuse en 400 ce qu'il ne sait pas porter.
     */
    Mono<PaymentMethod> register(Tenant tenant, PaymentMethod paymentMethod, MandateEvidence evidence);

    /** Détache un moyen de paiement supprimé (mandat révoqué, moyen Stripe détaché du client). */
    Mono<Void> detach(Tenant tenant, PaymentMethod paymentMethod);

    /**
     * Présente le paiement d'une facture. Rend la transaction avec son nouveau statut :
     * {@code succeeded}, {@code pending} (attendu hors ligne : virement, prélèvement présenté par
     * l'opérateur), {@code commited} (en cours chez le fournisseur) ou {@code failed}.
     */
    Mono<Transaction> charge(Tenant tenant, Transaction transaction, Invoice invoice, PaymentMethod paymentMethod);

    /**
     * Lit un événement envoyé par le fournisseur (webhook), signature vérifiée. Le fournisseur
     * manuel n'en reçoit aucun : 501 {@code feature_disabled}.
     */
    Mono<PaymentEvent> parseEvent(String payload, String signature);
}
