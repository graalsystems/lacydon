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
 * The choice of payment provider (ADR 0036). The ACTIVE provider is Stripe when it is
 * configured, the manual provider otherwise: it is the one that registers NEW payment methods.
 * An already registered payment method stays with the one that registered it
 * ({@code payment_method.provider}): a mandate declared with the manual provider is still revoked and
 * debited by hand after Stripe has been configured.
 *
 * <p>The adapters are read LAZILY: when the billing storage module is
 * turned off by its flag, {@code DisabledModulePorts} registers in their place a 501 stub whose
 * every method throws — querying it at construction would prevent the application from starting.</p>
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

    /** For tests: the given adapters, without a Spring context. */
    public static PaymentProviders of(PaymentProviderAdapter... adapters) {
        return new PaymentProviders(List.of(adapters));
    }

    /** Stripe if it is configured, otherwise the manual provider. */
    public PaymentProviderAdapter active() {
        return find(PaymentProviderAdapter.STRIPE)
                .or(() -> find(PaymentProviderAdapter.MANUAL))
                .orElseThrow(() -> new FeatureDisabledException("billing.payment-provider"));
    }

    /** The provider that carries this payment method; failing that (old row), the active one. */
    public PaymentProviderAdapter of(PaymentMethod paymentMethod) {
        String provider = paymentMethod == null ? null : paymentMethod.getProvider();
        if (provider == null || provider.isBlank() || "platform".equals(provider)) {
            return find(PaymentProviderAdapter.MANUAL).orElseGet(this::active);
        }
        return find(provider).orElseThrow(() -> StandardErrorCodes.PAYMENT_PROVIDER_UNSUPPORTED
                .wrapAsException(paymentMethod.getId(), provider));
    }

    /**
     * The manual provider, whatever the active one: that of the SEPA mandates declared at sign-up
     * (2026-10-19), which are signed without an external service even when Stripe is configured.
     */
    public PaymentProviderAdapter manual() {
        return find(PaymentProviderAdapter.MANUAL).orElseThrow(() -> new FeatureDisabledException("billing.payment-provider"));
    }

    /** Stripe, if it is configured; otherwise 501 {@code billing.stripe}. */
    public PaymentProviderAdapter stripe() {
        return find(PaymentProviderAdapter.STRIPE).orElseThrow(() -> new FeatureDisabledException("billing.stripe"));
    }

    private Optional<PaymentProviderAdapter> find(String name) {
        return this.adapters.get().stream().filter(a -> name.equals(a.name())).findFirst();
    }
}
