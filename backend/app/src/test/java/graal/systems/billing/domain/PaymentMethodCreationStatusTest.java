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
 * The old {@code TODO ? check against 0?} of {@code createPaymentMethod} (2026-10-06): the status of a CREATED
 * payment method was computed against a zero cost. A trial opened by a tenant that had already consumed
 * more than its amount came out {@code succeeded} on creation, then {@code failed} on the first read back.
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
    @DisplayName("a trial created by a tenant that has already exceeded the trial amount comes out `failed`, as on re-read")
    void aTrialOverItsAmountIsFailedAtCreation() {
        spent(PaymentMethodManager.MAX_TRIAL_AMOUNT + 50);
        assertThat(trial().getStatus()).isEqualTo(Constants.FAILED);
    }

    @Test
    @DisplayName("a trial below its amount comes out `succeeded`")
    void aTrialUnderItsAmountSucceeds() {
        spent(10);
        assertThat(trial().getStatus()).isEqualTo(Constants.SUCCEEDED);
    }
}
