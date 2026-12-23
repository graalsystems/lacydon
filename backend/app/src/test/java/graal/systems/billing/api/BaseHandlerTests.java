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

// Debt 13: the InternalException handler is UNIQUE (app.errors); it used to come
// from a copy in each module's api package, which the slice context picked up.
@org.springframework.context.annotation.Import(graal.systems.app.errors.InternalErrorWebExceptionHandler.class)
public abstract class BaseHandlerTests {

    @MockitoBean
    protected InstantFactory instantFactory;

    // UsageHandler.create is reserved to the platform (sweep of writes, 2026-10-03)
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

    /** The SEPA direct debit file, {@code POST /sepa/direct-debits} (L01 wave 2, ADR 0038). */
    @MockitoBean
    protected SepaDirectDebitManagerInputPort sepaDirectDebitManagerInputPort;

    /** The "Subscription" page, {@code GET /subscription-usage} (ADR 0089, workstream 5). */
    @MockitoBean
    protected SubscriptionUsageManagerInputPort subscriptionUsageManagerInputPort;

    @MockitoBean
    protected TenantWebArgumentResolver tenantWebArgumentResolver;

    @MockitoBean
    protected TenantManagerInputPort tenantManagerInputPort;

    // "administrator" = isPlatformAdministrator (2026-10-03): a bare mock would return null; by default,
    // not the platform administrator.
    @org.junit.jupiter.api.BeforeEach
    void notThePlatformByDefault() {
        org.mockito.Mockito.when(this.rbacService.isPlatformAdministrator()).thenReturn(reactor.core.publisher.Mono.just(false));
    }
}
