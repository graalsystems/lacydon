package graal.systems.billing.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.billing.PaymentEvent;
import graal.systems.billing.PaymentProviderConfiguration;
import graal.systems.billing.PaymentSetup;
import graal.systems.billing.adapter.SubscriptionRepositoryAdapter;
import graal.systems.billing.port.PaymentProviderManagerInputPort;
import graal.systems.billing.port.TenantManagerInputPort;
import graal.systems.billing.port.TransactionManagerInputPort;
import graal.systems.core.Tenant;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

/**
 * The three {@code /stripe/*} operations of the contract, on the active payment provider
 * (ADR 0036). The first two answered 501 since the removal of Stripe (C6).
 *
 * <ul>
 *   <li>{@code GET /stripe/public-key}: the provider's configuration — Stripe's public key, or the
 *       bank transfer details and SEPA creditor identifier of the manual provider. Nothing about the
 *       tenant: readable by any authenticated member.</li>
 *   <li>{@code POST /stripe/create-setup-intent}: {@code /tenant/admin}, like any write of a
 *       payment method. Manual: a mandate reference to sign; Stripe: a SetupIntent.</li>
 *   <li>{@code POST /stripe/webhook}: called by Stripe, without a token, signature verified by
 *       the adapter; 501 {@code billing.stripe} without Stripe. The tenant comes from the metadata that
 *       graal-api put on the PaymentIntent, and the transaction is looked up IN that tenant.</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class PaymentProviderManager implements PaymentProviderManagerInputPort {

    private final PaymentProviders paymentProviders;
    private final SubscriptionRepositoryAdapter subscriptionRepositoryAdapter;
    private final TenantManagerInputPort tenantManagerInputPort;
    private final TransactionManagerInputPort transactionManagerInputPort;
    private final RbacService rbacService;

    /**
     * The configuration of the ACTIVE provider, completed (2026-11-06) with the bank transfer details and SEPA
     * creditor
     * of the MANUAL provider when the active one is Stripe: the bank transfer ({@code in_person}) and the declared
     * SEPA
     * mandate depend on no external provider, so the console offers them under Stripe too. What the active one says
     * itself takes precedence.
     */
    @Override
    public Mono<PaymentProviderConfiguration> configuration(Tenant tenant) {
        return Mono.defer(() -> {
            graal.systems.billing.adapter.PaymentProviderAdapter active = this.paymentProviders.active();
            if (graal.systems.billing.adapter.PaymentProviderAdapter.MANUAL.equals(active.name())) {
                return active.configuration(tenant);
            }
            return active.configuration(tenant).flatMap(configuration -> manualConfiguration(tenant)
                    .map(manual -> {
                        if (configuration.getBankTransfer() == null) {
                            configuration.setBankTransfer(manual.getBankTransfer());
                        }
                        if (configuration.getSepaCreditorIdentifier() == null) {
                            configuration.setSepaCreditorIdentifier(manual.getSepaCreditorIdentifier());
                        }
                        if (configuration.getSepaCreditorName() == null) {
                            configuration.setSepaCreditorName(manual.getSepaCreditorName());
                        }
                        return configuration;
                    })
                    .defaultIfEmpty(configuration));
        });
    }

    /** That of the manual provider, if it is there (it always is outside a test); empty otherwise. */
    private Mono<PaymentProviderConfiguration> manualConfiguration(Tenant tenant) {
        try {
            return this.paymentProviders.manual().configuration(tenant);
        } catch (graal.systems.core.FeatureDisabledException e) {
            return Mono.empty();
        }
    }

    @Override
    public Mono<PaymentSetup> createSetup(Tenant tenant) {
        return createSetup(tenant, null);
    }

    @Override
    public Mono<PaymentSetup> createSetup(Tenant tenant, String provider) {
        return this.rbacService.doIfPermission(tenant, CommonActions.TENANT, tenant.getId(), CommonActions.TENANT_ADMIN,
                Mono.defer(() -> {
                    String wanted = org.apache.commons.lang3.StringUtils.trimToNull(provider);
                    if (wanted != null && !graal.systems.billing.adapter.PaymentProviderAdapter.MANUAL.equals(wanted)) {
                        return Mono.error(graal.systems.billing.StandardErrorCodes.PAYMENT_PROVIDER_UNSUPPORTED.wrapAsException("setup", wanted));
                    }
                    graal.systems.billing.adapter.PaymentProviderAdapter adapter = wanted == null
                            ? this.paymentProviders.active()
                            : this.paymentProviders.manual();
                    return this.subscriptionRepositoryAdapter.findSubscriptions(tenant).next()
                            .map(java.util.Optional::of)
                            .defaultIfEmpty(java.util.Optional.empty())
                            .flatMap(subscription -> adapter.createSetup(tenant, subscription.orElse(null)));
                }));
    }

    @Override
    public Mono<Void> handleStripeEvent(String payload, String signature) {
        return Mono.defer(() -> this.paymentProviders.stripe().parseEvent(payload, signature))
                .flatMap(this::apply);
    }

    private Mono<Void> apply(PaymentEvent event) {
        if (event.type() == PaymentEvent.Type.IGNORED || event.tenantId() == null || event.remoteTransactionId() == null) {
            return Mono.empty();
        }
        String status = event.type() == PaymentEvent.Type.PAYMENT_SUCCEEDED ? "succeeded" : "failed";
        log.info("Stripe event {} for transaction {} of tenant {}", event.type(), event.remoteTransactionId(), event.tenantId());
        return this.tenantManagerInputPort.findTenantById(event.tenantId())
                .flatMap(tenant -> this.transactionManagerInputPort
                        .updateTransactionStatusByRemoteTransactionId(tenant, event.remoteTransactionId(), status))
                .then();
    }
}
