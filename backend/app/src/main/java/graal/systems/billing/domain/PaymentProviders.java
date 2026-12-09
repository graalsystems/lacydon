package graal.systems.billing.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.billing.StandardErrorCodes;
import graal.systems.billing.adapter.PaymentProviderAdapter;
import graal.systems.core.FeatureDisabledException;
import graal.systems.core.PaymentMethod;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Le choix du fournisseur de paiement (ADR 0036). Le fournisseur ACTIF est Stripe quand il est
 * configuré, le fournisseur manuel sinon : c'est lui qui enregistre les NOUVEAUX moyens de paiement.
 * Un moyen de paiement déjà enregistré reste chez celui qui l'a enregistré
 * ({@code payment_method.provider}) : un mandat déclaré au fournisseur manuel se révoque et se
 * prélève toujours à la main après que Stripe a été configuré.
 *
 * <p>Les adaptateurs sont lus PARESSEUSEMENT : quand le module de stockage de la facturation est
 * coupé par son drapeau, {@code DisabledModulePorts} enregistre à leur place un bouchon 501 dont
 * chaque méthode lève — l'interroger à la construction empêcherait l'application de démarrer.</p>
 */
@Service
public class PaymentProviders {

    private final Supplier<List<PaymentProviderAdapter>> adapters;

    @Autowired
    public PaymentProviders(ObjectProvider<PaymentProviderAdapter> adapters) {
        this.adapters = () -> adapters.orderedStream().toList();
    }

    private PaymentProviders(List<PaymentProviderAdapter> adapters) {
        this.adapters = () -> adapters;
    }

    /** Pour les tests : les adaptateurs donnés, sans contexte Spring. */
    public static PaymentProviders of(PaymentProviderAdapter... adapters) {
        return new PaymentProviders(List.of(adapters));
    }

    /** Stripe s'il est configuré, sinon le fournisseur manuel. */
    public PaymentProviderAdapter active() {
        return find(PaymentProviderAdapter.STRIPE)
                .or(() -> find(PaymentProviderAdapter.MANUAL))
                .orElseThrow(() -> new FeatureDisabledException("billing.payment-provider"));
    }

    /** Le fournisseur qui porte ce moyen de paiement ; à défaut (ancienne ligne), l'actif. */
    public PaymentProviderAdapter of(PaymentMethod paymentMethod) {
        String provider = paymentMethod == null ? null : paymentMethod.getProvider();
        if (provider == null || provider.isBlank() || "platform".equals(provider)) {
            return find(PaymentProviderAdapter.MANUAL).orElseGet(this::active);
        }
        return find(provider).orElseThrow(() -> StandardErrorCodes.PAYMENT_PROVIDER_UNSUPPORTED
                .wrapAsException(paymentMethod.getId(), provider));
    }

    /**
     * Le fournisseur manuel, quel que soit l'actif : celui des mandats SEPA déclarés à l'inscription
     * (2026-10-19), qui se signent sans service externe même quand Stripe est configuré.
     */
    public PaymentProviderAdapter manual() {
        return find(PaymentProviderAdapter.MANUAL).orElseThrow(() -> new FeatureDisabledException("billing.payment-provider"));
    }

    /** Stripe, s'il est configuré ; sinon 501 {@code billing.stripe}. */
    public PaymentProviderAdapter stripe() {
        return find(PaymentProviderAdapter.STRIPE).orElseThrow(() -> new FeatureDisabledException("billing.stripe"));
    }

    private Optional<PaymentProviderAdapter> find(String name) {
        return this.adapters.get().stream().filter(a -> name.equals(a.name())).findFirst();
    }
}
