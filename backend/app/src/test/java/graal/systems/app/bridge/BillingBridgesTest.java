package graal.systems.app.bridge;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.billing.Subscription;
import graal.systems.billing.port.CostManagerInputPort;
import graal.systems.billing.port.PaymentMethodManagerInputPort;
import graal.systems.billing.port.SubscriptionManagerInputPort;
import graal.systems.billing.port.TenantManagerInputPort;
import graal.systems.billing.port.UsageManagerInputPort;
import graal.systems.core.Company;
import graal.systems.core.Contact;
import graal.systems.core.CostStats;
import graal.systems.core.SepaDetails;
import graal.systems.core.InternalException;
import graal.systems.core.PaymentMethod;
import graal.systems.core.ProductType;
import graal.systems.core.SharedConstants;
import graal.systems.core.Tenant;
import graal.systems.core.TrialDetails;
import graal.systems.core.Usage;
import graal.systems.core.date.InstantFactory;
import graal.systems.support.SubscriptionDetails;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.jwt.Jwt;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import javax.money.Monetary;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

import static graal.systems.app.bridge.IamBridgesTest.assertNamedError;
import static graal.systems.app.bridge.InternalCallTest.currentAuthentication;
import static graal.systems.app.bridge.InternalCallTest.tenant;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Les ponts billing : un test par pont (cinq beans), et ce que la frontiere HTTP imposait —
 * l'emetteur plateforme que {@code SubscriptionManager} exige, le locataire relu, la copie de ce
 * qui est transmis, la boucle d'usages.
 */
class BillingBridgesTest {

    private static final Instant NOW = Instant.parse("2026-09-27T12:00:00Z");

    private final TenantManagerInputPort tenants = mock(TenantManagerInputPort.class);
    private final PaymentMethodManagerInputPort paymentMethods = mock(PaymentMethodManagerInputPort.class);
    private final SubscriptionManagerInputPort subscriptions = mock(SubscriptionManagerInputPort.class);
    private final CostManagerInputPort costs = mock(CostManagerInputPort.class);
    private final UsageManagerInputPort usages = mock(UsageManagerInputPort.class);
    private final InstantFactory instantFactory = mock(InstantFactory.class);

    private final BillingBridges bridges = new BillingBridges(new InternalCall("", "graal-internal", "platform-admin"),
            this.tenants, this.paymentMethods, this.subscriptions, this.costs, this.usages, this.instantFactory);

    private final Tenant tenant = tenant("energie-demo");
    private final Tenant billingTenant = tenant("energie-demo");
    private final List<Authentication> seen = new ArrayList<>();

    @BeforeEach
    void before() {
        when(this.tenants.findTenantById("energie-demo")).thenReturn(Mono.just(this.billingTenant).hide());
        when(this.tenants.findTenantById("inconnu")).thenReturn(Mono.<Tenant>empty().hide());
        when(this.instantFactory.now()).thenReturn(NOW);
    }

    private <T> Mono<T> observed(T value) {
        return currentAuthentication().doOnNext(this.seen::add).flatMap(a -> Mono.justOrEmpty(value));
    }

    /**
     * Le pont est APPELE depuis un fil non bloquant de Reactor, pas seulement souscrit : un
     * {@code block()} a l'assemblage leverait aussi {@code IllegalStateException}.
     */
    private static <T> T call(Supplier<Mono<T>> mono) {
        return Mono.defer(mono).subscribeOn(Schedulers.parallel()).block();
    }

    @Test
    @DisplayName("support : PaymentMethodAdapter, sur une copie, details compris")
    void supportPaymentMethodBridge() {
        var bridge = this.bridges.supportPaymentMethodBridge();
        when(this.paymentMethods.createPaymentMethod(eq(this.billingTenant), any())).thenAnswer(i -> {
            // Ce que PaymentMethodManager fait vraiment : il ecrit dans ce qu'il recoit.
            PaymentMethod received = i.getArgument(1);
            received.setId("pm-1");
            ((TrialDetails) received.getDetails()).setExpire(NOW);
            return observed(received);
        });
        PaymentMethod trial = new PaymentMethod();
        trial.setDetails(new TrialDetails());

        call(() -> bridge.createPaymentMethod(this.tenant, trial));

        assertThat(trial.getId()).as("le moyen de paiement du ticket reste intact").isNull();
        assertThat(((TrialDetails) trial.getDetails()).getExpire()).as("ses details aussi").isNull();
        assertInternal(1);

        // Le convertisseur de l'adaptateur Feign refusait des details inconnus : refus conserve.
        assertNamedError(() -> call(() -> bridge.createPaymentMethod(this.tenant, new PaymentMethod())), "UNKNOWN");
        // Un corps vide : rien a creer, rien de cree.
        call(() -> bridge.createPaymentMethod(this.tenant, null));
        verify(this.paymentMethods, times(1)).createPaymentMethod(any(), any());
    }

    @Test
    @DisplayName("support : un essai venu de l'inscription (publique) ne choisit ni « sans limite », ni son échéance, ni son plafond")
    void signupTrialCarriesNoPrivilegedBound() {
        var bridge = this.bridges.supportPaymentMethodBridge();
        List<TrialDetails> received = new ArrayList<>();
        when(this.paymentMethods.createPaymentMethod(eq(this.billingTenant), any())).thenAnswer(i -> {
            PaymentMethod pm = i.getArgument(1);
            received.add((TrialDetails) pm.getDetails());
            return observed(pm);
        });
        TrialDetails asked = new TrialDetails();
        asked.setUnlimited(true);
        asked.setExpire(Instant.parse("2099-01-01T00:00:00Z"));
        asked.setAmount(javax.money.Monetary.getDefaultAmountFactory().setCurrency("EUR").setNumber(1_000_000).create());
        PaymentMethod trial = new PaymentMethod();
        trial.setDetails(asked);

        call(() -> bridge.createPaymentMethod(this.tenant, trial));

        // Le pont agit sous l'identité interne, que billing tient pour la plateforme : il ne doit rien lui transmettre.
        assertThat(received).hasSize(1);
        assertThat(received.get(0).getUnlimited()).isNull();
        assertThat(received.get(0).getExpire()).isNull();
        assertThat(received.get(0).getAmount()).isNull();
        assertThat(asked.getUnlimited()).as("le ticket reste intact").isTrue();
    }

    @Test
    @DisplayName("support : TenantBillingAdapter, abonnement de l'inscription ; suppression non branchee")
    void supportTenantBillingBridge() {
        var bridge = this.bridges.supportTenantBillingBridge();
        when(this.subscriptions.createSubscription(eq(this.billingTenant), any())).thenAnswer(i -> observed(i.getArgument(1)));
        SubscriptionDetails details = new SubscriptionDetails();
        Company company = new Company();
        company.setName("Energie SA");
        company.setCity("Paris");
        company.setWebsite("https://energie.test");
        company.setVatId("FR00");
        Contact contact = new Contact();
        contact.setEmail("claire@energie.test");
        details.setCompany(company);
        details.setContact(contact);

        call(() -> bridge.createSubscription(this.tenant, details));

        ArgumentCaptor<Subscription> subscription = ArgumentCaptor.forClass(Subscription.class);
        verify(this.subscriptions).createSubscription(eq(this.billingTenant), subscription.capture());
        // Ville en lettres, site et TVA : le modele d'echange les perdait (ou levait sur la ville).
        assertThat(subscription.getValue().getCompany()).isEqualTo(company).isNotSameAs(company);
        assertThat(subscription.getValue().getContact()).isEqualTo(contact).isNotSameAs(contact);
        assertThat(subscription.getValue().getId()).isNull();
        // SubscriptionManager.createSubscription n'accepte que l'emetteur plateforme.
        assertInternal(1);
        // deletePaymentMethod (501 support-payment-method-deletion) est retiree du port le 2026-10-19 : la
        // suppression est servie par DELETE /paymentmethods/{id} (PaymentMethodManager.deletePaymentMethodById).
        assertThat(graal.systems.support.adapter.TenantBillingAdapter.class.getDeclaredMethods())
                .extracting(java.lang.reflect.Method::getName).containsExactly("createSubscription");
    }

    @Test
    @DisplayName("support : PaymentMethodAdapter, mandat SEPA declare a l'inscription — fournisseur manuel, identite interne, copie")
    void supportSepaMandateBridge() {
        var bridge = this.bridges.supportPaymentMethodBridge();
        when(this.paymentMethods.createPaymentMethodUnderNewMandate(eq(this.billingTenant), any(), any())).thenAnswer(i -> {
            PaymentMethod received = i.getArgument(1);
            received.setId("pm-sepa");
            return observed(received);
        });
        SepaDetails sepa = new SepaDetails();
        sepa.setHolderName("Energie SA");
        sepa.setIban("FR7630006000011234567890189");
        PaymentMethod declared = new PaymentMethod();
        declared.setDetails(sepa);

        call(() -> bridge.declareSepaMandate(this.tenant, declared, new graal.systems.support.SignatureEvidence("203.0.113.7", "Mozilla/5.0")));

        ArgumentCaptor<graal.systems.billing.MandateEvidence> evidence = ArgumentCaptor.forClass(graal.systems.billing.MandateEvidence.class);
        verify(this.paymentMethods).createPaymentMethodUnderNewMandate(eq(this.billingTenant), any(), evidence.capture());
        assertThat(evidence.getValue()).isEqualTo(new graal.systems.billing.MandateEvidence("203.0.113.7", "Mozilla/5.0"));
        assertThat(declared.getId()).as("le moyen de paiement du ticket reste intact").isNull();
        assertInternal(1);

        // Autre chose qu'un prelevement SEPA : refuse avant billing.
        PaymentMethod trial = new PaymentMethod();
        trial.setDetails(new TrialDetails());
        assertNamedError(() -> call(() -> bridge.declareSepaMandate(this.tenant, trial, null)), "INVALID_PAYMENT_METHOD");
        verify(this.paymentMethods, times(1)).createPaymentMethodUnderNewMandate(any(), any(), any());
    }

    @Test
    @DisplayName("system : CostRepositoryAdapter, le total sur dix ans")
    void systemCostRepositoryBridge() {
        CostStats stats = new CostStats();
        stats.setTotal(Monetary.getDefaultAmountFactory().setCurrency("EUR").setNumber(12.5).create());
        when(this.costs.getCostsForTenant(eq(this.billingTenant), any(), any())).thenReturn(observed(stats));

        assertThat(call(() -> this.bridges.systemCostRepositoryBridge().findCumulativeCosts(this.tenant))).isEqualTo(12.5d);

        ArgumentCaptor<Instant> from = ArgumentCaptor.forClass(Instant.class);
        ArgumentCaptor<Instant> to = ArgumentCaptor.forClass(Instant.class);
        verify(this.costs).getCostsForTenant(eq(this.billingTenant), from.capture(), to.capture());
        assertThat(Duration.between(from.getValue(), to.getValue())).isEqualTo(Duration.ofDays(3650));
        assertThat(to.getValue()).isEqualTo(NOW);
        assertInternal(1);
    }

    @Test
    @DisplayName("system : PaymentMethodRepositoryAdapter, vide reste vide, erreur reste erreur")
    void systemPaymentMethodRepositoryBridge() {
        var bridge = this.bridges.systemPaymentMethodRepositoryBridge();
        PaymentMethod favorite = new PaymentMethod();
        when(this.paymentMethods.findFavoriteOrRandomValidPaymentMethod(this.billingTenant)).thenReturn(observed(favorite));
        assertThat(call(() -> bridge.findFavoriteOrRandomValidPaymentMethod(this.tenant))).isSameAs(favorite);

        when(this.paymentMethods.findFavoriteOrRandomValidPaymentMethod(this.billingTenant)).thenReturn(observed(null));
        assertThat(call(() -> bridge.findFavoriteOrRandomValidPaymentMethod(this.tenant))).isNull();

        when(this.paymentMethods.findFavoriteOrRandomValidPaymentMethod(this.billingTenant)).thenReturn(Mono.error(
                graal.systems.billing.StandardErrorCodes.PAYMENT_VALID_METHOD_NOT_FOUND.wrapAsException()));
        assertNamedError(() -> call(() -> bridge.findFavoriteOrRandomValidPaymentMethod(this.tenant)), "PAYMENT_VALID_METHOD_NOT_FOUND");
        assertInternal(2);
    }

    @Test
    @DisplayName("system : UsageRepositoryAdapter, un usage, puis un lot un par un, derniere erreur a la fin")
    void systemUsageRepositoryBridge() {
        var bridge = this.bridges.systemUsageRepositoryBridge();
        when(this.usages.recordUsage(eq(this.billingTenant), any())).thenAnswer(i -> {
            Usage received = i.getArgument(1);
            if ("casse".equals(received.getProductReference())) {
                return Mono.error(new IllegalStateException("base indisponible"));
            }
            received.setId("usage-" + received.getProductReference());
            return observed(received);
        });

        Usage egress = usage("egress");
        Usage created = call(() -> bridge.createUsage(this.tenant, egress));
        assertThat(created.getId()).isEqualTo("usage-egress");
        assertThat(egress.getId()).as("l'usage de l'appelant reste intact").isNull();

        List<Usage> batch = call(() -> bridge.createUsages(this.tenant, List.of(usage("a"), usage("b"))));
        assertThat(batch).extracting(Usage::getId).containsExactly("usage-a", "usage-b");

        // Comme la boucle Feign : un echec n'arrete pas les suivants, et l'erreur tombe a la fin.
        assertThatThrownBy(() -> call(() -> bridge.createUsages(this.tenant, List.of(usage("casse"), usage("c")))))
                .isInstanceOf(IllegalStateException.class);
        ArgumentCaptor<Usage> sent = ArgumentCaptor.forClass(Usage.class);
        verify(this.usages, times(5)).recordUsage(eq(this.billingTenant), sent.capture());
        assertThat(sent.getAllValues()).extracting(Usage::getProductReference).containsExactly("egress", "a", "b", "casse", "c");
        assertInternal(4);
    }

    @Test
    @DisplayName("locataire inconnu de billing : TENANT_NOT_FOUND avant le gestionnaire")
    void anUnknownTenantIsRefusedBeforeTheManager() {
        assertNamedError(() -> call(() -> this.bridges.systemUsageRepositoryBridge().createUsage(tenant("inconnu"), usage("x"))), "TENANT_NOT_FOUND");
        verify(this.usages, never()).recordUsage(any(), any());
        assertThatThrownBy(() -> call(() -> this.bridges.supportTenantBillingBridge().createSubscription(tenant("inconnu"), new SubscriptionDetails())))
                .isInstanceOf(InternalException.class);
        verify(this.subscriptions, never()).createSubscription(any(), any());
    }

    private void assertInternal(int calls) {
        assertThat(this.seen).hasSize(calls).allSatisfy(a ->
                assertThat(((Jwt) a.getPrincipal()).getIssuer().toString()).endsWith(SharedConstants.ADMIN_REALM_FULL));
    }

    private static Usage usage(String reference) {
        Usage usage = new Usage();
        usage.setProductType(ProductType.EGRESS);
        usage.setProductReference(reference);
        usage.setQuantity(1L);
        return usage;
    }
}
