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
import graal.systems.billing.adapter.LocalPaymentMethodRepositoryAdapter;
import graal.systems.billing.adapter.PaymentProviderAdapter;
import graal.systems.billing.port.CostManagerInputPort;
import graal.systems.core.CostStats;
import graal.systems.core.InPersonDetails;
import graal.systems.core.InternalException;
import graal.systems.core.PaymentMethod;
import graal.systems.core.SepaDetails;
import graal.systems.core.Tenant;
import graal.systems.core.TrialDetails;
import graal.systems.core.date.DefaultInstantFactory;
import graal.systems.security.rbac.RbacService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import javax.money.Monetary;
import javax.money.MonetaryAmount;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The trial with NO end and NO cap (2026-11-06) and the SEPA mandate declared under Stripe: what
 * {@link PaymentMethodManager} grants to the PLATFORM administrator and refuses to everyone else, tenant
 * administrator included.
 */
class PaymentMethodTrialTest {

    private final Tenant tenant = new Tenant();
    private LocalPaymentMethodRepositoryAdapter local;
    private PaymentProviderAdapter manual;
    private PaymentProviderAdapter stripe;
    private CostManagerInputPort costs;
    private RbacService rbac;
    private PaymentMethodManager manager;
    private final List<PaymentMethod> stored = new ArrayList<>();
    private boolean platform;
    private boolean machine;

    @BeforeEach
    void before() {
        this.tenant.setId("operator");
        this.local = Mockito.mock(LocalPaymentMethodRepositoryAdapter.class);
        this.manual = Mockito.mock(PaymentProviderAdapter.class);
        this.stripe = Mockito.mock(PaymentProviderAdapter.class);
        Mockito.when(this.manual.name()).thenReturn(PaymentProviderAdapter.MANUAL);
        Mockito.when(this.stripe.name()).thenReturn(PaymentProviderAdapter.STRIPE);
        this.costs = Mockito.mock(CostManagerInputPort.class);
        this.rbac = Mockito.mock(RbacService.class);
        Mockito.when(this.rbac.doIfPermission(ArgumentMatchers.any(), ArgumentMatchers.anyString(), ArgumentMatchers.anyString(),
                ArgumentMatchers.anyString(), ArgumentMatchers.<Mono<Object>>any())).thenAnswer(a -> a.getArgument(4));
        // The trial only looks at the HUMAN administrator (review of 2026-11-07); `machine` simulates the bridges'
        // internal call (InternalCall): platform administrator, never human.
        Mockito.when(this.rbac.isPlatformAdministrator()).thenAnswer(a -> Mono.just(this.platform || this.machine));
        Mockito.when(this.rbac.isHumanPlatformAdministrator()).thenAnswer(a -> Mono.just(this.platform));
        Mockito.when(this.local.findPaymentMethods(ArgumentMatchers.any())).thenAnswer(a -> Flux.fromIterable(List.copyOf(this.stored)));
        Mockito.when(this.local.createPaymentMethod(ArgumentMatchers.any(), ArgumentMatchers.any())).thenAnswer(a -> {
            PaymentMethod pm = a.getArgument(1);
            this.stored.add(pm);
            return Mono.just(pm);
        });
        Mockito.when(this.local.updatePaymentMethodDetails(ArgumentMatchers.any(), ArgumentMatchers.any())).thenAnswer(a -> Mono.just(a.getArgument(1)));
        Mockito.when(this.local.findPaymentMethodById(ArgumentMatchers.any(), ArgumentMatchers.anyString())).thenAnswer(a ->
                Mono.justOrEmpty(this.stored.stream().filter(pm -> pm.getId().equals(a.getArgument(1))).findFirst()));
        Mockito.when(this.local.deletePaymentMethod(ArgumentMatchers.any(), ArgumentMatchers.any())).thenAnswer(a -> {
            this.stored.remove((PaymentMethod) a.getArgument(1));
            return Mono.empty();
        });
        Mockito.when(this.local.updateFavoritePaymentMethod(ArgumentMatchers.any(), ArgumentMatchers.any())).thenAnswer(a -> {
            PaymentMethod favorite = a.getArgument(1);
            this.stored.forEach(pm -> pm.setFavorite(pm.getId().equals(favorite.getId())));
            return Mono.empty();
        });
        Mockito.when(this.manual.register(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any())).thenAnswer(a -> {
            PaymentMethod pm = a.getArgument(1);
            pm.setProvider(PaymentProviderAdapter.MANUAL);
            pm.setStatus(Constants.SUCCEEDED);
            return Mono.just(pm);
        });
        Mockito.when(this.manual.detach(ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(Mono.empty());
        spent(0);
        // Stripe configured: it is the active one.
        this.manager = new PaymentMethodManager(this.local, PaymentProviders.of(this.stripe, this.manual), this.costs,
                new DefaultInstantFactory(), this.rbac);
    }

    private void spent(int amount) {
        CostStats stats = new CostStats();
        stats.setTotal(eurosAmount(amount));
        Mockito.when(this.costs.getCostsForTenant(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(Mono.just(stats));
    }

    private static MonetaryAmount eurosAmount(Number amount) {
        return Monetary.getDefaultAmountFactory().setCurrency(Constants.DEFAULT_CURRENCY).setNumber(amount)
                .setContext(Constants.DEFAULT_MONETARY_CONTEXT).create();
    }

    private PaymentMethod create(TrialDetails details) {
        PaymentMethod pm = new PaymentMethod();
        pm.setDetails(details);
        return this.manager.createPaymentMethod(this.tenant, pm, MandateEvidence.none()).block();
    }

    private static TrialDetails unlimited() {
        TrialDetails trial = new TrialDetails();
        trial.setUnlimited(true);
        return trial;
    }

    private static String code(Throwable e) {
        return e instanceof InternalException i ? i.getError().getCode() : String.valueOf(e);
    }

    @Test
    @DisplayName("the PLATFORM administrator sets a trial with no end and no cap: valid even beyond €200")
    void platformCreatesAnUnlimitedTrial() {
        this.platform = true;
        spent(PaymentMethodManager.MAX_TRIAL_AMOUNT * 50);
        PaymentMethod pm = create(unlimited());
        TrialDetails trial = (TrialDetails) pm.getDetails();
        assertThat(trial.getUnlimited()).isTrue();
        assertThat(trial.getExpire()).isNull();
        assertThat(trial.getAmount()).isNull();
        assertThat(pm.getStatus()).isEqualTo(Constants.SUCCEEDED);
        assertThat(pm.getProvider()).isEqualTo("platform");
        assertThat(pm.getFavorite()).as("only method: favorite").isTrue();
        Mockito.verifyNoInteractions(this.stripe);
    }

    @Test
    @DisplayName("a TENANT administrator does not create one for themselves: 403 UNAUTHORIZED, nothing written")
    void tenantAdministratorCannotCreateAnUnlimitedTrial() {
        this.platform = false;
        assertThatThrownBy(() -> create(unlimited())).satisfies(e -> assertThat(code(e)).isEqualTo("UNAUTHORIZED"));
        assertThat(this.stored).isEmpty();
    }

    @Test
    @DisplayName("a tenant administrator's trial keeps its limits: 30 days and €200, whatever the body says")
    void tenantAdministratorTrialKeepsItsBounds() {
        this.platform = false;
        TrialDetails asked = new TrialDetails();
        asked.setExpire(Instant.parse("2099-01-01T00:00:00Z"));
        asked.setAmount(eurosAmount(1_000_000));
        TrialDetails trial = (TrialDetails) create(asked).getDetails();
        assertThat(trial.getExpire()).isBefore(Instant.now().plus(31, ChronoUnit.DAYS));
        assertThat(trial.getAmount().getNumber().intValue()).isEqualTo(PaymentMethodManager.MAX_TRIAL_AMOUNT);
        assertThat(trial.getUnlimited()).isNull();
    }

    @Test
    @DisplayName("the platform administrator sets their own end date and their own cap")
    void platformSetsItsOwnBounds() {
        this.platform = true;
        TrialDetails asked = new TrialDetails();
        asked.setExpire(Instant.parse("2099-01-01T00:00:00Z"));
        asked.setAmount(eurosAmount(5000));
        spent(1000);
        PaymentMethod pm = create(asked);
        TrialDetails trial = (TrialDetails) pm.getDetails();
        assertThat(trial.getExpire()).isEqualTo(Instant.parse("2099-01-01T00:00:00Z"));
        assertThat(trial.getAmount().getNumber().intValue()).isEqualTo(5000);
        assertThat(pm.getStatus()).isEqualTo(Constants.SUCCEEDED);
    }

    @Test
    @DisplayName("PATCH to “unlimited”: 403 for a tenant administrator, written for the platform")
    void onlyThePlatformChangesATrial() {
        this.platform = true;
        PaymentMethod bounded = create(new TrialDetails());
        PaymentMethod patched = copy(bounded);
        TrialDetails details = (TrialDetails) patched.getDetails();
        details.setUnlimited(true);

        this.platform = false;
        assertThatThrownBy(() -> this.manager.updatePaymentMethod(this.tenant, bounded, patched).block())
                .satisfies(e -> assertThat(code(e)).isEqualTo("UNAUTHORIZED"));
        Mockito.verify(this.local, Mockito.never()).updatePaymentMethodDetails(ArgumentMatchers.any(), ArgumentMatchers.any());

        this.platform = true;
        spent(PaymentMethodManager.MAX_TRIAL_AMOUNT * 10);
        PaymentMethod written = this.manager.updatePaymentMethod(this.tenant, bounded, patched).block();
        TrialDetails after = (TrialDetails) written.getDetails();
        assertThat(after.getUnlimited()).isTrue();
        assertThat(after.getExpire()).as("unlimited = no end date").isNull();
        assertThat(after.getAmount()).isNull();
        assertThat(written.getStatus()).isEqualTo(Constants.SUCCEEDED);
        Mockito.verify(this.local).updatePaymentMethodDetails(ArgumentMatchers.eq(this.tenant), ArgumentMatchers.same(patched));
    }

    @Test
    @DisplayName("a trial does not become something else (and vice versa): 400 INVALID_PAYMENT_METHOD")
    void aTrialKeepsItsType() {
        this.platform = true;
        PaymentMethod trial = create(new TrialDetails());
        PaymentMethod transfer = copy(trial);
        transfer.setDetails(new InPersonDetails());
        assertThatThrownBy(() -> this.manager.updatePaymentMethod(this.tenant, trial, transfer).block())
                .satisfies(e -> assertThat(code(e)).isEqualTo("INVALID_PAYMENT_METHOD"));
    }

    @Test
    @DisplayName("a PATCH of the favorite on a trial does not touch the details and does not require the platform")
    void favoriteOfATrialIsNotADetailsChange() {
        this.platform = false;
        PaymentMethod trial = create(new TrialDetails());
        PaymentMethod same = copy(trial);
        // The amount read back by a JSON Patch does not have the same scale: it is not a change.
        ((TrialDetails) same.getDetails()).setAmount(eurosAmount(new BigDecimal("200.00")));
        assertThat(PaymentMethodManager.sameDetails(trial.getDetails(), same.getDetails())).isTrue();
    }

    @Test
    @DisplayName("removing the favorite trial: the platform can, the favorite moves to bank transfer; a tenant gets CAN_NOT_DELETE_FAVORITE")
    void platformRemovesTheFavoriteTrial() {
        this.platform = true;
        PaymentMethod trial = create(unlimited());
        PaymentMethod transferInput = new PaymentMethod();
        transferInput.setDetails(new InPersonDetails());
        PaymentMethod transfer = this.manager.createPaymentMethod(this.tenant, transferInput, MandateEvidence.none()).block();
        assertThat(trial.getFavorite()).isTrue();
        assertThat(transfer.getFavorite()).isFalse();

        this.platform = false;
        assertThatThrownBy(() -> this.manager.deletePaymentMethodById(this.tenant, trial.getId()).block())
                .satisfies(e -> assertThat(code(e)).isEqualTo("CAN_NOT_DELETE_FAVORITE"));

        this.platform = true;
        this.manager.deletePaymentMethodById(this.tenant, trial.getId()).block();
        assertThat(this.stored).extracting(PaymentMethod::getId).containsExactly(transfer.getId());
        assertThat(transfer.getFavorite()).as("the favorite moved to bank transfer").isTrue();
    }

    @Test
    @DisplayName("Stripe active: a DECLARED SEPA mandate (UMR GRAAL-…) is signed with the manual provider, never with Stripe")
    void declaredSepaMandateStaysManualUnderStripe() {
        PaymentMethod sepa = new PaymentMethod();
        SepaDetails details = new SepaDetails();
        details.setIban("FR7630006000011234567890189");
        details.setHolderName("Operator");
        sepa.setDetails(details);
        sepa.setRemotePaymentMethodId("GRAAL-K7MW3QX9PZ4TB2HD");
        PaymentMethod created = this.manager.createPaymentMethod(this.tenant, sepa, MandateEvidence.none()).block();
        assertThat(created.getProvider()).isEqualTo(PaymentProviderAdapter.MANUAL);
        Mockito.verify(this.manual).register(ArgumentMatchers.eq(this.tenant), ArgumentMatchers.any(), ArgumentMatchers.any());
        Mockito.verify(this.stripe, Mockito.never()).register(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any());
    }

    @Test
    @DisplayName("Stripe active: a pm_… method stays with Stripe")
    void stripePaymentMethodStaysWithStripe() {
        Mockito.when(this.stripe.register(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any())).thenAnswer(a -> Mono.just(a.getArgument(1)));
        PaymentMethod sepa = new PaymentMethod();
        sepa.setDetails(new SepaDetails());
        sepa.setRemotePaymentMethodId("pm_1Pabc");
        this.manager.createPaymentMethod(this.tenant, sepa, MandateEvidence.none()).block();
        Mockito.verify(this.stripe).register(ArgumentMatchers.eq(this.tenant), ArgumentMatchers.any(), ArgumentMatchers.any());
        Mockito.verify(this.manual, Mockito.never()).register(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any());
    }

    /** What a PATCH handler does: a COPY (details included) of the row read back. */
    @Test
    @DisplayName("the internal call (InternalCall): platform administrator, but no open-ended trial (403), no limits of its own (defaults), no PATCH, no favorite removal")
    void theInternalCallIsNotAHumanPlatformAdministrator() {
        this.machine = true;
        assertThatThrownBy(() -> create(unlimited())).satisfies(e -> assertThat(code(e)).isEqualTo("UNAUTHORIZED"));
        assertThat(this.stored).isEmpty();

        TrialDetails asked = new TrialDetails();
        asked.setExpire(Instant.parse("2099-01-01T00:00:00Z"));
        asked.setAmount(eurosAmount(1_000_000));
        PaymentMethod trial = create(asked);
        TrialDetails details = (TrialDetails) trial.getDetails();
        assertThat(details.getExpire()).as("default: 30 days").isBefore(Instant.now().plus(31, ChronoUnit.DAYS));
        assertThat(details.getAmount().getNumber().intValue()).isEqualTo(PaymentMethodManager.MAX_TRIAL_AMOUNT);

        PaymentMethod patched = copy(trial);
        ((TrialDetails) patched.getDetails()).setUnlimited(true);
        assertThatThrownBy(() -> this.manager.updatePaymentMethod(this.tenant, trial, patched).block())
                .satisfies(e -> assertThat(code(e)).isEqualTo("UNAUTHORIZED"));

        assertThatThrownBy(() -> this.manager.deletePaymentMethodById(this.tenant, trial.getId()).block())
                .satisfies(e -> assertThat(code(e)).isEqualTo("CAN_NOT_DELETE_FAVORITE"));
        Mockito.verify(this.local, Mockito.never()).updatePaymentMethodDetails(ArgumentMatchers.any(), ArgumentMatchers.any());
    }

    @Test
    @DisplayName("tenant administrator: /details/expire alone, then /details/amount alone → 403")
    void oneBoundAloneIsStillAPlatformChange() {
        this.platform = true;
        PaymentMethod trial = create(new TrialDetails());
        this.platform = false;

        PaymentMethod expire = copy(trial);
        ((TrialDetails) expire.getDetails()).setExpire(Instant.parse("2099-01-01T00:00:00Z"));
        assertThatThrownBy(() -> this.manager.updatePaymentMethod(this.tenant, trial, expire).block())
                .satisfies(e -> assertThat(code(e)).isEqualTo("UNAUTHORIZED"));

        PaymentMethod amount = copy(trial);
        ((TrialDetails) amount.getDetails()).setAmount(eurosAmount(1_000_000));
        assertThatThrownBy(() -> this.manager.updatePaymentMethod(this.tenant, trial, amount).block())
                .satisfies(e -> assertThat(code(e)).isEqualTo("UNAUTHORIZED"));
        Mockito.verify(this.local, Mockito.never()).updatePaymentMethodDetails(ArgumentMatchers.any(), ArgumentMatchers.any());
    }

    @Test
    @DisplayName("/id and /status cannot be patched: 400 INVALID_PAYMENT_METHOD, even for the platform")
    void idAndStatusAreNotPatchable() {
        this.platform = true;
        PaymentMethod trial = create(new TrialDetails());

        PaymentMethod otherId = copy(trial);
        otherId.setId("another-medium");
        ((TrialDetails) otherId.getDetails()).setUnlimited(true);
        assertThatThrownBy(() -> this.manager.updatePaymentMethod(this.tenant, trial, otherId).block())
                .satisfies(e -> assertThat(code(e)).isEqualTo("INVALID_PAYMENT_METHOD"));

        PaymentMethod otherStatus = copy(trial);
        otherStatus.setStatus("failed");
        assertThatThrownBy(() -> this.manager.updatePaymentMethod(this.tenant, trial, otherStatus).block())
                .satisfies(e -> assertThat(code(e)).isEqualTo("INVALID_PAYMENT_METHOD"));
        Mockito.verify(this.local, Mockito.never()).updatePaymentMethodDetails(ArgumentMatchers.any(), ArgumentMatchers.any());
    }

    @Test
    @DisplayName("favorite: the status read is the one IN THE DATABASE — an invalid method does not become favorite")
    void theFavoriteReadsTheStoredStatus() {
        PaymentMethod failed = new PaymentMethod();
        failed.setId("pm-invalid");
        failed.setStatus("failed");
        failed.setFavorite(false);
        failed.setDetails(new InPersonDetails());
        PaymentMethod favorite = copy(failed);
        favorite.setFavorite(true);
        assertThatThrownBy(() -> this.manager.updatePaymentMethod(this.tenant, failed, favorite).block())
                .satisfies(e -> assertThat(code(e)).isEqualTo("CAN_NOT_SET_FAVORITE"));
        Mockito.verify(this.local, Mockito.never()).updateFavoritePaymentMethod(ArgumentMatchers.any(), ArgumentMatchers.any());
    }

    @Test
    @DisplayName("writing a trial targets the identifier of the OLD method")
    void theTrialIsWrittenOnTheOldId() {
        this.platform = true;
        PaymentMethod trial = create(new TrialDetails());
        PaymentMethod patched = copy(trial);
        ((TrialDetails) patched.getDetails()).setUnlimited(true);
        PaymentMethod written = this.manager.updatePaymentMethod(this.tenant, trial, patched).block();
        assertThat(written.getId()).isEqualTo(trial.getId());
        Mockito.verify(this.local).updatePaymentMethodDetails(ArgumentMatchers.eq(this.tenant),
                ArgumentMatchers.argThat(pm -> trial.getId().equals(pm.getId())));
    }

    private static PaymentMethod copy(PaymentMethod source) {
        PaymentMethod target = new PaymentMethod();
        target.setId(source.getId());
        target.setFavorite(source.getFavorite());
        target.setStatus(source.getStatus());
        target.setProvider(source.getProvider());
        target.setCreated(source.getCreated());
        if (source.getDetails() instanceof TrialDetails t) {
            TrialDetails d = new TrialDetails();
            d.setExpire(t.getExpire());
            d.setAmount(t.getAmount());
            d.setUnlimited(t.getUnlimited());
            target.setDetails(d);
        } else {
            target.setDetails(source.getDetails());
        }
        return target;
    }
}
