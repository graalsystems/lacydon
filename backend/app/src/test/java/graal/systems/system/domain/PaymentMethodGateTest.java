package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.adapter.PaymentMethodRepositoryAdapter;
import graal.systems.core.InternalException;
import graal.systems.core.PaymentMethod;
import graal.systems.core.Tenant;
import graal.systems.core.date.DefaultInstantFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.annotation.Value;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.lang.reflect.Field;
import java.util.Collections;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * The payment method guard — mandatory fix of the plan
 * ({@code docs/relaunch-plan.md} §2, "payment method gate … in JobManager, around l.308").
 *
 * <p>State found: {@code checkPaymentMethodAndCosts} required a valid payment method before
 * EVERY run, with no switch. The v1 scope removes Stripe and billing, and the only
 * remaining adapter is a Feign client looping back to itself: <strong>every run failed</strong>
 * with {@code NO_VALID_PAYMENT_METHOD}. The guard becomes an explicit flag, off by default.</p>
 */
@ExtendWith(MockitoExtension.class)
class PaymentMethodGateTest {

    @Mock
    private PaymentMethodRepositoryAdapter paymentMethodRepositoryAdapter;

    private JobManager jobManager;
    private Tenant tenant;

    @BeforeEach
    void before() {
        this.jobManager = new JobManager(new DefaultInstantFactory(), null, null, null, null, null,
                Collections.emptyList(), Collections.emptyList(), null, null, null, null, null, null,
                null, this.paymentMethodRepositoryAdapter, null, null, null, null, null, null);
        this.tenant = new Tenant();
        this.tenant.setId("energie-demo");
    }

    @Test
    @DisplayName("by default the guard is off: the run passes, and nothing is asked of billing")
    void byDefaultTheGateIsOff() {
        StepVerifier.create(this.jobManager.checkPaymentMethodAndCosts(this.tenant))
                .expectNext(true)
                .verifyComplete();

        // The point that matters: the adapter is not even called. Before the fix, that call
        // went to a Feign client looping back to the application itself.
        verifyNoInteractions(this.paymentMethodRepositoryAdapter);
    }

    @Test
    @DisplayName("guard armed and no payment method: the run is refused")
    void whenArmedAndNoPaymentMethodTheRunIsRefused() {
        this.jobManager.setPaymentMethodGateEnabled(true);
        when(this.paymentMethodRepositoryAdapter.findFavoriteOrRandomValidPaymentMethod(this.tenant))
                .thenReturn(Mono.empty());

        StepVerifier.create(this.jobManager.checkPaymentMethodAndCosts(this.tenant))
                .verifyErrorSatisfies(e -> assertThat(e)
                        .isInstanceOf(InternalException.class)
                        .hasMessageContaining("NO_VALID_PAYMENT_METHOD"));
    }

    @Test
    @DisplayName("guard armed and a valid payment method: the run passes")
    void whenArmedAndAPaymentMethodExistsTheRunPasses() {
        this.jobManager.setPaymentMethodGateEnabled(true);
        when(this.paymentMethodRepositoryAdapter.findFavoriteOrRandomValidPaymentMethod(this.tenant))
                .thenReturn(Mono.just(new PaymentMethod()));

        StepVerifier.create(this.jobManager.checkPaymentMethodAndCosts(this.tenant))
                .expectNext(true)
                .verifyComplete();
    }

    @Test
    @DisplayName("the three managers that carry the guard use the SAME flag")
    void theThreeManagersShareTheSameFlag() throws NoSuchFieldException {
        for (Class<?> manager : new Class<?>[]{JobManager.class, DataWarehouseManager.class, StreamManager.class}) {
            Field field = manager.getDeclaredField("paymentMethodGateEnabled");
            Value value = field.getAnnotation(Value.class);

            assertThat(value).as("%s does not inject the flag", manager.getSimpleName()).isNotNull();
            assertThat(value.value())
                    .as("%s: default value", manager.getSimpleName())
                    .isEqualTo("${graal.billing.payment-method-gate.enabled:false}");
        }
    }
}
