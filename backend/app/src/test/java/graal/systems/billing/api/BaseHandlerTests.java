package graal.systems.billing.api;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.billing.port.*;
import graal.systems.core.date.InstantFactory;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

// Dette 13 : le gestionnaire des InternalException est UNIQUE (app.errors) ; il venait avant
// d'une copie dans le paquet api de chaque module, que le contexte de tranche ramassait.
@org.springframework.context.annotation.Import(graal.systems.app.errors.InternalErrorWebExceptionHandler.class)
public abstract class BaseHandlerTests {

    @MockitoBean
    protected InstantFactory instantFactory;

    // UsageHandler.create est réservé à la plateforme (balayage des écritures, 2026-10-03)
    @MockitoBean
    protected graal.systems.security.rbac.RbacService rbacService;

    @MockitoBean
    protected InvoiceManagerInputPort invoiceManagerInputPort;

    @MockitoBean
    protected CostManagerInputPort costManagerInputPort;

    @MockitoBean
    protected PriceManagerInputPort priceManagerInputPort;

    @MockitoBean
    protected SubscriptionManagerInputPort subscriptionManagerInputPort;

    @MockitoBean
    protected PaymentMethodManagerInputPort paymentMethodManagerInputPort;

    @MockitoBean
    protected TransactionManagerInputPort transactionManagerInputPort;

    @MockitoBean
    protected UsageManagerInputPort usageManagerInputPort;

    /** Les routes {@code /stripe/*} (L01, ADR 0036). */
    @MockitoBean
    protected graal.systems.billing.port.PaymentProviderManagerInputPort paymentProviderManagerInputPort;

    /** Le fichier de prélèvement SEPA, {@code POST /sepa/direct-debits} (L01 vague 2, ADR 0038). */
    @MockitoBean
    protected SepaDirectDebitManagerInputPort sepaDirectDebitManagerInputPort;

    /** La page « Abonnement », {@code GET /subscription-usage} (ADR 0089, chantier 5). */
    @MockitoBean
    protected SubscriptionUsageManagerInputPort subscriptionUsageManagerInputPort;

    @MockitoBean
    protected TenantWebArgumentResolver tenantWebArgumentResolver;

    @MockitoBean
    protected TenantManagerInputPort tenantManagerInputPort;

    // « administrateur » = isPlatformAdministrator (2026-10-03) : un mock nu rendrait null ; par défaut,
    // pas l'administrateur de la plateforme.
    @org.junit.jupiter.api.BeforeEach
    void notThePlatformByDefault() {
        org.mockito.Mockito.when(this.rbacService.isPlatformAdministrator()).thenReturn(reactor.core.publisher.Mono.just(false));
    }
}
