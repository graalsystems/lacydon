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
 * Les trois opérations {@code /stripe/*} du contrat, sur le fournisseur de paiement actif
 * (ADR 0036). Les deux premières répondaient 501 depuis le retrait de Stripe (C6).
 *
 * <ul>
 *   <li>{@code GET /stripe/public-key} : la configuration du fournisseur — clé publique de Stripe, ou
 *       coordonnées de virement et identifiant créancier SEPA du fournisseur manuel. Rien du
 *       locataire : lisible par tout membre authentifié.</li>
 *   <li>{@code POST /stripe/create-setup-intent} : {@code /tenant/admin}, comme toute écriture d'un
 *       moyen de paiement. Manuel : une référence de mandat à signer ; Stripe : un SetupIntent.</li>
 *   <li>{@code POST /stripe/webhook} : appelé par Stripe, sans jeton, signature vérifiée par
 *       l'adaptateur ; 501 {@code billing.stripe} sans Stripe. Le locataire vient de la métadonnée que
 *       graal-api a posée sur le PaymentIntent, et la transaction est cherchée DANS ce locataire.</li>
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
     * La configuration du fournisseur ACTIF, complétée (2026-11-06) des coordonnées de virement et du créancier SEPA
     * du fournisseur MANUEL quand l'actif est Stripe : le virement ({@code in_person}) et le mandat SEPA déclaré ne
     * dépendent d'aucun fournisseur externe, la console les propose donc aussi sous Stripe. Ce que l'actif dit
     * lui-même l'emporte.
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

    /** Celle du fournisseur manuel, s'il est là (il l'est toujours hors d'un test) ; vide sinon. */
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
