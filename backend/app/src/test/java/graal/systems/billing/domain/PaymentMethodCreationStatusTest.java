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
import graal.systems.billing.adapter.LocalPaymentMethodRepositoryAdapter;
import graal.systems.billing.adapter.PaymentProviderAdapter;
import graal.systems.billing.port.CostManagerInputPort;
import graal.systems.core.CostStats;
import graal.systems.core.PaymentMethod;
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

import static org.assertj.core.api.Assertions.assertThat;

/**
 * L'ancien {@code TODO ? check against 0?} de {@code createPaymentMethod} (2026-10-06) : le statut d'un moyen
 * de paiement CRÉÉ se calculait contre un coût nul. Un essai ouvert par un locataire qui avait déjà consommé
 * plus que son montant sortait {@code succeeded} à la création, puis {@code failed} à la première relecture.
 */
class PaymentMethodCreationStatusTest {

    private final Tenant tenant = new Tenant();
    private CostManagerInputPort costs;
    private PaymentMethodManager manager;

    @BeforeEach
    void before() {
        this.tenant.setId("energie-demo");
        LocalPaymentMethodRepositoryAdapter local = Mockito.mock(LocalPaymentMethodRepositoryAdapter.class);
        PaymentProviderAdapter remote = Mockito.mock(PaymentProviderAdapter.class);
        Mockito.when(remote.name()).thenReturn(PaymentProviderAdapter.MANUAL);
        this.costs = Mockito.mock(CostManagerInputPort.class);
        RbacService rbac = Mockito.mock(RbacService.class);
        Mockito.when(rbac.doIfPermission(ArgumentMatchers.any(), ArgumentMatchers.anyString(), ArgumentMatchers.anyString(),
                ArgumentMatchers.anyString(), ArgumentMatchers.<Mono<Object>>any())).thenAnswer(a -> a.getArgument(4));
        Mockito.when(local.findPaymentMethods(ArgumentMatchers.any())).thenReturn(Flux.empty());
        Mockito.when(local.createPaymentMethod(ArgumentMatchers.any(), ArgumentMatchers.any())).thenAnswer(a -> Mono.just(a.getArgument(1)));
        Mockito.when(remote.register(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any())).thenAnswer(a -> Mono.just(a.getArgument(1)));
        this.manager = new PaymentMethodManager(local, PaymentProviders.of(remote), this.costs, new DefaultInstantFactory(), rbac);
    }

    private void spent(int amount) {
        CostStats stats = new CostStats();
        stats.setTotal(Monetary.getDefaultAmountFactory().setCurrency(Constants.DEFAULT_CURRENCY).setNumber(amount)
                .setContext(Constants.DEFAULT_MONETARY_CONTEXT).create());
        Mockito.when(this.costs.getCostsForTenant(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(Mono.just(stats));
    }

    private PaymentMethod trial() {
        PaymentMethod pm = new PaymentMethod();
        pm.setDetails(new TrialDetails());
        return this.manager.createPaymentMethod(this.tenant, pm).block();
    }

    @Test
    @DisplayName("un essai créé par un locataire qui a déjà dépassé le montant d'essai sort `failed`, comme à la relecture")
    void aTrialOverItsAmountIsFailedAtCreation() {
        spent(PaymentMethodManager.MAX_TRIAL_AMOUNT + 50);
        assertThat(trial().getStatus()).isEqualTo(Constants.FAILED);
    }

    @Test
    @DisplayName("un essai sous son montant sort `succeeded`")
    void aTrialUnderItsAmountSucceeds() {
        spent(10);
        assertThat(trial().getStatus()).isEqualTo(Constants.SUCCEEDED);
    }
}
