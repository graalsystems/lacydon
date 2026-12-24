package graal.systems.billing.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.billing.Constants;
import graal.systems.billing.MandateEvidence;
import graal.systems.billing.PaymentSetup;
import graal.systems.billing.adapter.LocalPaymentMethodRepositoryAdapter;
import graal.systems.billing.adapter.PaymentProviderAdapter;
import graal.systems.billing.port.CostManagerInputPort;
import graal.systems.core.CostStats;
import graal.systems.core.InPersonDetails;
import graal.systems.core.InternalException;
import graal.systems.core.PaymentMethod;
import graal.systems.core.SepaDetails;
import graal.systems.core.Tenant;
import graal.systems.core.date.DefaultInstantFactory;
import graal.systems.security.rbac.RbacService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import javax.money.Monetary;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@code PaymentMethodManager#createPaymentMethodUnderNewMandate} (2026-10-19): the SEPA mandate declared at
 * signup is signed by the MANUAL provider — UMR drawn for the tenant then signed in the same
 * act —, even when Stripe is the active provider; under {@code /tenant/admin}, like
 * {@code POST /paymentmethods}.
 */
class PaymentMethodSignupMandateTest {

    private final Tenant tenant = new Tenant();
    private LocalPaymentMethodRepositoryAdapter local;
    private PaymentProviderAdapter manual;
    private PaymentProviderAdapter stripe;
    private RbacService rbac;
    private PaymentMethodManager manager;

    @BeforeEach
    void before() {
        this.tenant.setId("energie-sa");
        this.local = Mockito.mock(LocalPaymentMethodRepositoryAdapter.class);
        this.manual = Mockito.mock(PaymentProviderAdapter.class);
        this.stripe = Mockito.mock(PaymentProviderAdapter.class);
        Mockito.when(this.manual.name()).thenReturn(PaymentProviderAdapter.MANUAL);
        Mockito.when(this.stripe.name()).thenReturn(PaymentProviderAdapter.STRIPE);
        PaymentSetup setup = new PaymentSetup();
        setup.setProvider(PaymentProviderAdapter.MANUAL);
        setup.setMandateReference("GRAAL-ABCDEFGHJKLMNPQR");
        Mockito.when(this.manual.createSetup(ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(Mono.just(setup));
        Mockito.when(this.manual.register(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any())).thenAnswer(a -> {
            PaymentMethod pm = a.getArgument(1);
            pm.setProvider(PaymentProviderAdapter.MANUAL);
            pm.setStatus(Constants.SUCCEEDED);
            return Mono.just(pm);
        });
        CostManagerInputPort costs = Mockito.mock(CostManagerInputPort.class);
        CostStats stats = new CostStats();
        stats.setTotal(Monetary.getDefaultAmountFactory().setCurrency(Constants.DEFAULT_CURRENCY).setNumber(0)
                .setContext(Constants.DEFAULT_MONETARY_CONTEXT).create());
        Mockito.when(costs.getCostsForTenant(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(Mono.just(stats));
        this.rbac = Mockito.mock(RbacService.class);
        Mockito.when(this.rbac.doIfPermission(ArgumentMatchers.any(), ArgumentMatchers.anyString(), ArgumentMatchers.anyString(),
                ArgumentMatchers.anyString(), ArgumentMatchers.<Mono<Object>>any())).thenAnswer(a -> a.getArgument(4));
        Mockito.when(this.local.findPaymentMethods(ArgumentMatchers.any())).thenReturn(Flux.empty());
        Mockito.when(this.local.createPaymentMethod(ArgumentMatchers.any(), ArgumentMatchers.any())).thenAnswer(a -> Mono.just(a.getArgument(1)));
        // Stripe configured AND active: the declared mandate still goes to the manual provider.
        this.manager = new PaymentMethodManager(this.local, PaymentProviders.of(this.stripe, this.manual), costs, new DefaultInstantFactory(), this.rbac);
    }

    private static PaymentMethod sepa() {
        SepaDetails sepa = new SepaDetails();
        sepa.setHolderName("Energie SA");
        sepa.setIban("FR7630006000011234567890189");
        PaymentMethod pm = new PaymentMethod();
        pm.setDetails(sepa);
        return pm;
    }

    @Test
    @DisplayName("UMR drawn for the tenant then signed by the manual provider, proof transmitted; Stripe never called")
    void theManualProviderDrawsAndSignsTheMandate() {
        MandateEvidence evidence = new MandateEvidence("203.0.113.7", "Mozilla/5.0");

        PaymentMethod created = this.manager.createPaymentMethodUnderNewMandate(this.tenant, sepa(), evidence).block();

        assertThat(created.getRemotePaymentMethodId()).isEqualTo("GRAAL-ABCDEFGHJKLMNPQR");
        assertThat(created.getProvider()).isEqualTo(PaymentProviderAdapter.MANUAL);
        assertThat(created.getStatus()).isEqualTo(Constants.SUCCEEDED);
        assertThat(created.getFavorite()).as("the tenant's first payment method").isTrue();
        Mockito.verify(this.manual).createSetup(ArgumentMatchers.same(this.tenant), ArgumentMatchers.isNull());
        ArgumentCaptor<PaymentMethod> registered = ArgumentCaptor.forClass(PaymentMethod.class);
        Mockito.verify(this.manual).register(ArgumentMatchers.same(this.tenant), registered.capture(), ArgumentMatchers.eq(evidence));
        assertThat(registered.getValue().getRemotePaymentMethodId()).isEqualTo("GRAAL-ABCDEFGHJKLMNPQR");
        Mockito.verify(this.local).createPaymentMethod(ArgumentMatchers.same(this.tenant), ArgumentMatchers.any());
        Mockito.verify(this.stripe, Mockito.never()).createSetup(ArgumentMatchers.any(), ArgumentMatchers.any());
        Mockito.verify(this.stripe, Mockito.never()).register(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any());
    }

    @Test
    @DisplayName("without /tenant/admin: refused, no UMR drawn, nothing written")
    void itRequiresTheTenantAdministrator() {
        Mockito.when(this.rbac.doIfPermission(ArgumentMatchers.any(), ArgumentMatchers.anyString(), ArgumentMatchers.anyString(),
                ArgumentMatchers.anyString(), ArgumentMatchers.<Mono<Object>>any())).thenReturn(Mono.error(new IllegalStateException("UNAUTHORIZED")));

        assertThatThrownBy(() -> this.manager.createPaymentMethodUnderNewMandate(this.tenant, sepa(), MandateEvidence.none()).block())
                .hasMessageContaining("UNAUTHORIZED");
        Mockito.verify(this.rbac).doIfPermission(ArgumentMatchers.same(this.tenant), ArgumentMatchers.eq(graal.systems.security.rbac.CommonActions.TENANT),
                ArgumentMatchers.eq("energie-sa"), ArgumentMatchers.eq(graal.systems.security.rbac.CommonActions.TENANT_ADMIN), ArgumentMatchers.<Mono<Object>>any());
        Mockito.verify(this.manual, Mockito.never()).createSetup(ArgumentMatchers.any(), ArgumentMatchers.any());
        Mockito.verify(this.local, Mockito.never()).createPaymentMethod(ArgumentMatchers.any(), ArgumentMatchers.any());
    }

    @Test
    @DisplayName("anything other than a SEPA direct debit: 400 INVALID_PAYMENT_METHOD, no UMR drawn")
    void onlyASepaDirectDebitIsAccepted() {
        PaymentMethod transfer = new PaymentMethod();
        transfer.setDetails(new InPersonDetails());

        assertThatThrownBy(() -> this.manager.createPaymentMethodUnderNewMandate(this.tenant, transfer, MandateEvidence.none()).block())
                .isInstanceOfSatisfying(InternalException.class, e -> assertThat(e.getError().getCode()).isEqualTo("INVALID_PAYMENT_METHOD"));
        Mockito.verify(this.manual, Mockito.never()).createSetup(ArgumentMatchers.any(), ArgumentMatchers.any());
    }
}
