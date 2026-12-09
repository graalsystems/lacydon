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
 * L'essai SANS fin ni plafond (2026-11-06) et le mandat SEPA déclaré sous Stripe : ce que
 * {@link PaymentMethodManager} accorde à l'administrateur de la PLATEFORME et refuse à tout autre, administrateur de
 * locataire compris.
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
        this.tenant.setId("operateur");
        this.local = Mockito.mock(LocalPaymentMethodRepositoryAdapter.class);
        this.manual = Mockito.mock(PaymentProviderAdapter.class);
        this.stripe = Mockito.mock(PaymentProviderAdapter.class);
        Mockito.when(this.manual.name()).thenReturn(PaymentProviderAdapter.MANUAL);
        Mockito.when(this.stripe.name()).thenReturn(PaymentProviderAdapter.STRIPE);
        this.costs = Mockito.mock(CostManagerInputPort.class);
        this.rbac = Mockito.mock(RbacService.class);
        Mockito.when(this.rbac.doIfPermission(ArgumentMatchers.any(), ArgumentMatchers.anyString(), ArgumentMatchers.anyString(),
                ArgumentMatchers.anyString(), ArgumentMatchers.<Mono<Object>>any())).thenAnswer(a -> a.getArgument(4));
        // L'essai ne regarde que l'administrateur HUMAIN (revue du 2026-11-07) ; `machine` simule l'appel interne
        // des ponts (InternalCall) : administrateur de la plateforme, jamais humain.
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
        // Stripe configuré : c'est lui, l'actif.
        this.manager = new PaymentMethodManager(this.local, PaymentProviders.of(this.stripe, this.manual), this.costs,
                new DefaultInstantFactory(), this.rbac);
    }

    private void spent(int amount) {
        CostStats stats = new CostStats();
        stats.setTotal(euros(amount));
        Mockito.when(this.costs.getCostsForTenant(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(Mono.just(stats));
    }

    private static MonetaryAmount euros(Number amount) {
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
    @DisplayName("l'administrateur de la PLATEFORME pose un essai sans fin ni plafond : valide même au-delà de 200 €")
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
        assertThat(pm.getFavorite()).as("seul moyen : favori").isTrue();
        Mockito.verifyNoInteractions(this.stripe);
    }

    @Test
    @DisplayName("un administrateur de LOCATAIRE ne s'en crée pas un : 403 UNAUTHORIZED, rien d'écrit")
    void tenantAdministratorCannotCreateAnUnlimitedTrial() {
        this.platform = false;
        assertThatThrownBy(() -> create(unlimited())).satisfies(e -> assertThat(code(e)).isEqualTo("UNAUTHORIZED"));
        assertThat(this.stored).isEmpty();
    }

    @Test
    @DisplayName("l'essai d'un administrateur de locataire garde ses bornes : 30 jours et 200 €, quoi que dise le corps")
    void tenantAdministratorTrialKeepsItsBounds() {
        this.platform = false;
        TrialDetails asked = new TrialDetails();
        asked.setExpire(Instant.parse("2099-01-01T00:00:00Z"));
        asked.setAmount(euros(1_000_000));
        TrialDetails trial = (TrialDetails) create(asked).getDetails();
        assertThat(trial.getExpire()).isBefore(Instant.now().plus(31, ChronoUnit.DAYS));
        assertThat(trial.getAmount().getNumber().intValue()).isEqualTo(PaymentMethodManager.MAX_TRIAL_AMOUNT);
        assertThat(trial.getUnlimited()).isNull();
    }

    @Test
    @DisplayName("l'administrateur de la plateforme pose sa propre échéance et son propre plafond")
    void platformSetsItsOwnBounds() {
        this.platform = true;
        TrialDetails asked = new TrialDetails();
        asked.setExpire(Instant.parse("2099-01-01T00:00:00Z"));
        asked.setAmount(euros(5000));
        spent(1000);
        PaymentMethod pm = create(asked);
        TrialDetails trial = (TrialDetails) pm.getDetails();
        assertThat(trial.getExpire()).isEqualTo(Instant.parse("2099-01-01T00:00:00Z"));
        assertThat(trial.getAmount().getNumber().intValue()).isEqualTo(5000);
        assertThat(pm.getStatus()).isEqualTo(Constants.SUCCEEDED);
    }

    @Test
    @DisplayName("PATCH vers « sans limite » : 403 pour un administrateur de locataire, écrit pour la plateforme")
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
        assertThat(after.getExpire()).as("sans limite = sans échéance").isNull();
        assertThat(after.getAmount()).isNull();
        assertThat(written.getStatus()).isEqualTo(Constants.SUCCEEDED);
        Mockito.verify(this.local).updatePaymentMethodDetails(ArgumentMatchers.eq(this.tenant), ArgumentMatchers.same(patched));
    }

    @Test
    @DisplayName("un essai ne devient pas autre chose (et inversement) : 400 INVALID_PAYMENT_METHOD")
    void aTrialKeepsItsType() {
        this.platform = true;
        PaymentMethod trial = create(new TrialDetails());
        PaymentMethod transfer = copy(trial);
        transfer.setDetails(new InPersonDetails());
        assertThatThrownBy(() -> this.manager.updatePaymentMethod(this.tenant, trial, transfer).block())
                .satisfies(e -> assertThat(code(e)).isEqualTo("INVALID_PAYMENT_METHOD"));
    }

    @Test
    @DisplayName("un PATCH du favori sur un essai ne touche pas aux détails et ne demande pas la plateforme")
    void favoriteOfATrialIsNotADetailsChange() {
        this.platform = false;
        PaymentMethod trial = create(new TrialDetails());
        PaymentMethod same = copy(trial);
        // Le montant relu par un JSON Patch n'a pas la même échelle : ce n'est pas un changement.
        ((TrialDetails) same.getDetails()).setAmount(euros(new BigDecimal("200.00")));
        assertThat(PaymentMethodManager.sameDetails(trial.getDetails(), same.getDetails())).isTrue();
    }

    @Test
    @DisplayName("retirer l'essai favori : la plateforme le peut, le favori passe au virement ; un locataire reçoit CAN_NOT_DELETE_FAVORITE")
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
        assertThat(transfer.getFavorite()).as("le favori est passé au virement").isTrue();
    }

    @Test
    @DisplayName("Stripe actif : un mandat SEPA DÉCLARÉ (RUM GRAAL-…) se signe chez le fournisseur manuel, jamais chez Stripe")
    void declaredSepaMandateStaysManualUnderStripe() {
        PaymentMethod sepa = new PaymentMethod();
        SepaDetails details = new SepaDetails();
        details.setIban("FR7630006000011234567890189");
        details.setHolderName("Operateur");
        sepa.setDetails(details);
        sepa.setRemotePaymentMethodId("GRAAL-K7MW3QX9PZ4TB2HD");
        PaymentMethod created = this.manager.createPaymentMethod(this.tenant, sepa, MandateEvidence.none()).block();
        assertThat(created.getProvider()).isEqualTo(PaymentProviderAdapter.MANUAL);
        Mockito.verify(this.manual).register(ArgumentMatchers.eq(this.tenant), ArgumentMatchers.any(), ArgumentMatchers.any());
        Mockito.verify(this.stripe, Mockito.never()).register(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any());
    }

    @Test
    @DisplayName("Stripe actif : un moyen pm_… reste chez Stripe")
    void stripePaymentMethodStaysWithStripe() {
        Mockito.when(this.stripe.register(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any())).thenAnswer(a -> Mono.just(a.getArgument(1)));
        PaymentMethod sepa = new PaymentMethod();
        sepa.setDetails(new SepaDetails());
        sepa.setRemotePaymentMethodId("pm_1Pabc");
        this.manager.createPaymentMethod(this.tenant, sepa, MandateEvidence.none()).block();
        Mockito.verify(this.stripe).register(ArgumentMatchers.eq(this.tenant), ArgumentMatchers.any(), ArgumentMatchers.any());
        Mockito.verify(this.manual, Mockito.never()).register(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any());
    }

    /** Ce que fait le handler d'un PATCH : une COPIE (détails compris) de la ligne relue. */
    @Test
    @DisplayName("l'appel interne (InternalCall) : administrateur de la plateforme, mais ni essai sans fin (403), ni bornes à lui (défauts), ni PATCH, ni retrait du favori")
    void theInternalCallIsNotAHumanPlatformAdministrator() {
        this.machine = true;
        assertThatThrownBy(() -> create(unlimited())).satisfies(e -> assertThat(code(e)).isEqualTo("UNAUTHORIZED"));
        assertThat(this.stored).isEmpty();

        TrialDetails asked = new TrialDetails();
        asked.setExpire(Instant.parse("2099-01-01T00:00:00Z"));
        asked.setAmount(euros(1_000_000));
        PaymentMethod trial = create(asked);
        TrialDetails details = (TrialDetails) trial.getDetails();
        assertThat(details.getExpire()).as("défaut : 30 jours").isBefore(Instant.now().plus(31, ChronoUnit.DAYS));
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
    @DisplayName("administrateur de locataire : /details/expire seul, puis /details/amount seul → 403")
    void oneBoundAloneIsStillAPlatformChange() {
        this.platform = true;
        PaymentMethod trial = create(new TrialDetails());
        this.platform = false;

        PaymentMethod expire = copy(trial);
        ((TrialDetails) expire.getDetails()).setExpire(Instant.parse("2099-01-01T00:00:00Z"));
        assertThatThrownBy(() -> this.manager.updatePaymentMethod(this.tenant, trial, expire).block())
                .satisfies(e -> assertThat(code(e)).isEqualTo("UNAUTHORIZED"));

        PaymentMethod amount = copy(trial);
        ((TrialDetails) amount.getDetails()).setAmount(euros(1_000_000));
        assertThatThrownBy(() -> this.manager.updatePaymentMethod(this.tenant, trial, amount).block())
                .satisfies(e -> assertThat(code(e)).isEqualTo("UNAUTHORIZED"));
        Mockito.verify(this.local, Mockito.never()).updatePaymentMethodDetails(ArgumentMatchers.any(), ArgumentMatchers.any());
    }

    @Test
    @DisplayName("/id et /status ne se patchent pas : 400 INVALID_PAYMENT_METHOD, même pour la plateforme")
    void idAndStatusAreNotPatchable() {
        this.platform = true;
        PaymentMethod trial = create(new TrialDetails());

        PaymentMethod otherId = copy(trial);
        otherId.setId("un-autre-moyen");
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
    @DisplayName("favori : le statut lu est celui EN BASE — un moyen invalide ne devient pas favori")
    void theFavoriteReadsTheStoredStatus() {
        PaymentMethod failed = new PaymentMethod();
        failed.setId("pm-invalide");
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
    @DisplayName("l'écriture d'un essai vise l'identifiant de l'ANCIEN moyen")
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
