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
 * La garde du moyen de paiement — correctif obligatoire du plan
 * ({@code docs/plan-relance.md} §2, « gate moyen de paiement … dans JobManager, vers la l.308 »).
 *
 * <p>Etat trouve : {@code checkPaymentMethodAndCosts} exigeait un moyen de paiement valide avant
 * CHAQUE run, sans interrupteur. Le perimetre v1 supprime Stripe et la facturation, et le seul
 * adaptateur restant est un client Feign en boucle sur soi-meme : <strong>tout run echouait</strong>
 * sur {@code NO_VALID_PAYMENT_METHOD}. La garde devient un drapeau explicite, coupe par defaut.</p>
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
    @DisplayName("par defaut la garde est coupee : le run passe, et rien n'est demande a la facturation")
    void byDefaultTheGateIsOff() {
        StepVerifier.create(this.jobManager.checkPaymentMethodAndCosts(this.tenant))
                .expectNext(true)
                .verifyComplete();

        // Le point qui compte : on n'appelle meme pas l'adaptateur. Avant le correctif, cet appel
        // partait vers un client Feign en boucle sur l'application elle-meme.
        verifyNoInteractions(this.paymentMethodRepositoryAdapter);
    }

    @Test
    @DisplayName("garde armee et aucun moyen de paiement : le run est refuse")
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
    @DisplayName("garde armee et un moyen de paiement valide : le run passe")
    void whenArmedAndAPaymentMethodExistsTheRunPasses() {
        this.jobManager.setPaymentMethodGateEnabled(true);
        when(this.paymentMethodRepositoryAdapter.findFavoriteOrRandomValidPaymentMethod(this.tenant))
                .thenReturn(Mono.just(new PaymentMethod()));

        StepVerifier.create(this.jobManager.checkPaymentMethodAndCosts(this.tenant))
                .expectNext(true)
                .verifyComplete();
    }

    @Test
    @DisplayName("les trois gestionnaires qui portent la garde utilisent le MEME drapeau")
    void theThreeManagersShareTheSameFlag() throws NoSuchFieldException {
        for (Class<?> manager : new Class<?>[]{JobManager.class, DataWarehouseManager.class, StreamManager.class}) {
            Field field = manager.getDeclaredField("paymentMethodGateEnabled");
            Value value = field.getAnnotation(Value.class);

            assertThat(value).as("%s n'injecte pas le drapeau", manager.getSimpleName()).isNotNull();
            assertThat(value.value())
                    .as("%s : valeur par defaut", manager.getSimpleName())
                    .isEqualTo("${graal.billing.payment-method-gate.enabled:false}");
        }
    }
}
