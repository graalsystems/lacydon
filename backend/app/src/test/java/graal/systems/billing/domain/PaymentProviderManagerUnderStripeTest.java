package graal.systems.billing.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.billing.BankTransferCoordinates;
import graal.systems.billing.PaymentProviderConfiguration;
import graal.systems.billing.PaymentSetup;
import graal.systems.billing.adapter.PaymentProviderAdapter;
import graal.systems.billing.adapter.SubscriptionRepositoryAdapter;
import graal.systems.billing.port.TenantManagerInputPort;
import graal.systems.billing.port.TransactionManagerInputPort;
import graal.systems.core.InternalException;
import graal.systems.core.Tenant;
import graal.systems.security.rbac.RbacService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Under Stripe (2026-11-06): the bank transfer and the declared SEPA mandate depend on no external provider. The
 * returned configuration keeps Stripe's publishable key AND carries the bank transfer details and the SEPA
 * creditor of the manual provider; {@code ?provider=manual} draws a UMR from it.
 */
class PaymentProviderManagerUnderStripeTest {

    private final Tenant tenant = new Tenant();
    private PaymentProviderAdapter manual;
    private PaymentProviderAdapter stripe;
    private PaymentProviderManager manager;

    @BeforeEach
    void before() {
        this.tenant.setId("operator");
        this.manual = Mockito.mock(PaymentProviderAdapter.class);
        this.stripe = Mockito.mock(PaymentProviderAdapter.class);
        Mockito.when(this.manual.name()).thenReturn(PaymentProviderAdapter.MANUAL);
        Mockito.when(this.stripe.name()).thenReturn(PaymentProviderAdapter.STRIPE);
        PaymentProviderConfiguration manualConfiguration = new PaymentProviderConfiguration();
        manualConfiguration.setProvider(PaymentProviderAdapter.MANUAL);
        BankTransferCoordinates bank = new BankTransferCoordinates();
        bank.setBeneficiary("Operator");
        bank.setIban("FR7630006000011234567890189");
        manualConfiguration.setBankTransfer(bank);
        manualConfiguration.setSepaCreditorIdentifier("FR12ZZZ123456");
        manualConfiguration.setSepaCreditorName("Operator");
        Mockito.when(this.manual.configuration(ArgumentMatchers.any())).thenReturn(Mono.just(manualConfiguration));
        PaymentProviderConfiguration stripeConfiguration = new PaymentProviderConfiguration();
        stripeConfiguration.setProvider(PaymentProviderAdapter.STRIPE);
        stripeConfiguration.setPublicKey("pk_test_x");
        Mockito.when(this.stripe.configuration(ArgumentMatchers.any())).thenReturn(Mono.just(stripeConfiguration));
        SubscriptionRepositoryAdapter subscriptions = Mockito.mock(SubscriptionRepositoryAdapter.class);
        Mockito.when(subscriptions.findSubscriptions(ArgumentMatchers.any())).thenReturn(Flux.empty());
        RbacService rbac = Mockito.mock(RbacService.class);
        Mockito.when(rbac.doIfPermission(ArgumentMatchers.any(), ArgumentMatchers.anyString(), ArgumentMatchers.anyString(),
                ArgumentMatchers.anyString(), ArgumentMatchers.<Mono<Object>>any())).thenAnswer(a -> a.getArgument(4));
        this.manager = new PaymentProviderManager(PaymentProviders.of(this.stripe, this.manual), subscriptions,
                Mockito.mock(TenantManagerInputPort.class), Mockito.mock(TransactionManagerInputPort.class), rbac);
    }

    @Test
    @DisplayName("configuration: Stripe and its publishable key, PLUS the bank transfer and the SEPA creditor of the manual provider")
    void configurationCarriesTheManualMeansToo() {
        PaymentProviderConfiguration configuration = this.manager.configuration(this.tenant).block();
        assertThat(configuration.getProvider()).isEqualTo(PaymentProviderAdapter.STRIPE);
        assertThat(configuration.getPublicKey()).isEqualTo("pk_test_x");
        assertThat(configuration.getBankTransfer().getIban()).isEqualTo("FR7630006000011234567890189");
        assertThat(configuration.getSepaCreditorIdentifier()).isEqualTo("FR12ZZZ123456");
        assertThat(configuration.getSepaCreditorName()).isEqualTo("Operator");
    }

    @Test
    @DisplayName("?provider=manual: the UMR comes from the manual provider; without a parameter, Stripe; other value, 400")
    void setupByProvider() {
        PaymentSetup rum = new PaymentSetup();
        rum.setMandateReference("GRAAL-K7MW3QX9PZ4TB2HD");
        Mockito.when(this.manual.createSetup(ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(Mono.just(rum));
        PaymentSetup intent = new PaymentSetup();
        intent.setClientSecret("seti_x_secret_y");
        Mockito.when(this.stripe.createSetup(ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(Mono.just(intent));

        assertThat(this.manager.createSetup(this.tenant, "manual").block().getMandateReference()).isEqualTo("GRAAL-K7MW3QX9PZ4TB2HD");
        assertThat(this.manager.createSetup(this.tenant, null).block().getClientSecret()).isEqualTo("seti_x_secret_y");
        assertThat(this.manager.createSetup(this.tenant).block().getClientSecret()).isEqualTo("seti_x_secret_y");
        assertThatThrownBy(() -> this.manager.createSetup(this.tenant, "paypal").block())
                .isInstanceOf(InternalException.class)
                .satisfies(e -> assertThat(((InternalException) e).getError().getCode()).isEqualTo("PAYMENT_PROVIDER_UNSUPPORTED"));
    }
}
