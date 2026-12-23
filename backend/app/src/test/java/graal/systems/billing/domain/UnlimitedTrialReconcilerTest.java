// SPDX-License-Identifier: Apache-2.0
package graal.systems.billing.domain;

import graal.systems.billing.BillingMode;
import graal.systems.billing.Constants;
import graal.systems.billing.adapter.LocalPaymentMethodRepositoryAdapter;
import graal.systems.billing.adapter.TenantRegistryAdapter;
import graal.systems.core.PaymentMethod;
import graal.systems.core.Tenant;
import graal.systems.core.TrialDetails;
import graal.systems.jdbc.cluster.LeaderElection;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The tenants of {@code graal.billing.unlimited-trial-tenants} receive an endless, favorite trial, only once
 * (2026-11-08, tenant {@code operator}).
 */
class UnlimitedTrialReconcilerTest {

    private static final Instant NOW = Instant.parse("2026-11-08T20:00:00Z");

    private final LocalPaymentMethodRepositoryAdapter repository = mock(LocalPaymentMethodRepositoryAdapter.class);
    private final TenantRegistryAdapter tenants = mock(TenantRegistryAdapter.class);
    private final AtomicBoolean leader = new AtomicBoolean(true);
    private final Tenant operator = tenant("operator");

    private final LeaderElection election = new LeaderElection() {
        @Override
        public boolean isLeader() {
            return UnlimitedTrialReconcilerTest.this.leader.get();
        }

        @Override
        public Flux<Boolean> leadership() {
            return Flux.just(isLeader());
        }
    };

    private static Tenant tenant(String id) {
        Tenant tenant = new Tenant();
        tenant.setId(id);
        return tenant;
    }

    private static PaymentMethod method(graal.systems.core.Details details, boolean favorite) {
        PaymentMethod pm = new PaymentMethod();
        pm.setId("pm-" + System.nanoTime());
        pm.setDetails(details);
        pm.setFavorite(favorite);
        return pm;
    }

    private UnlimitedTrialReconciler reconciler(BillingMode mode, String ids) {
        return new UnlimitedTrialReconciler(this.repository, this.tenants, mode, this.election, () -> NOW,
                UnlimitedTrialReconciler.parse(ids), Duration.ofMinutes(10), "");
    }

    @BeforeEach
    void setUp() {
        when(this.tenants.findTenantById("operator")).thenReturn(Mono.just(this.operator));
        when(this.tenants.findTenantById("absent")).thenReturn(Mono.empty());
        when(this.repository.createPaymentMethod(any(), any())).thenAnswer(i -> Mono.just(i.getArgument(1)));
        when(this.repository.updateFavoritePaymentMethod(any(), any())).thenReturn(Mono.empty());
    }

    @Test
    @DisplayName("without a payment method: an open-ended trial, favorite, set by the platform")
    void createsUnlimitedTrial() {
        when(this.repository.findPaymentMethods(this.operator)).thenReturn(Flux.empty());

        assertThat(reconciler(BillingMode.SAAS, "operator").reconcile().block()).containsExactly("operator");

        ArgumentCaptor<PaymentMethod> created = ArgumentCaptor.forClass(PaymentMethod.class);
        verify(this.repository).createPaymentMethod(eq(this.operator), created.capture());
        PaymentMethod pm = created.getValue();
        assertThat(pm.getDetails()).isInstanceOfSatisfying(TrialDetails.class, t -> {
            assertThat(t.withoutLimit()).isTrue();
            assertThat(t.getExpire()).isNull();
            assertThat(t.getAmount()).isNull();
        });
        assertThat(pm.getProvider()).isEqualTo("platform");
        assertThat(pm.getStatus()).isEqualTo(Constants.SUCCEEDED);
        assertThat(pm.getFavorite()).isTrue();
        assertThat(pm.getCreated()).isEqualTo(NOW);
        verify(this.repository).updateFavoritePaymentMethod(this.operator, pm);
    }

    @Test
    @DisplayName("a card already favorite: the open-ended trial is added and becomes the favorite")
    void addsBesideOtherMethods() {
        when(this.repository.findPaymentMethods(this.operator))
                .thenReturn(Flux.just(method(new graal.systems.core.CreditCardDetails(), true)));

        assertThat(reconciler(BillingMode.SAAS, "operator").reconcile().block()).containsExactly("operator");
        verify(this.repository).updateFavoritePaymentMethod(eq(this.operator), any());
    }

    @Test
    @DisplayName("idempotent: an open-ended trial already present is neither recreated nor made favorite again")
    void idempotent() {
        TrialDetails unlimited = new TrialDetails();
        unlimited.setUnlimited(true);
        when(this.repository.findPaymentMethods(this.operator)).thenReturn(Flux.just(method(unlimited, false)));

        assertThat(reconciler(BillingMode.SAAS, "operator").reconcile().block()).isEmpty();
        verify(this.repository, never()).createPaymentMethod(any(), any());
        verify(this.repository, never()).updateFavoritePaymentMethod(any(), any());
    }

    @Test
    @DisplayName("a BOUNDED trial does not count: the open-ended trial is added")
    void boundedTrialDoesNotCount() {
        TrialDetails bounded = new TrialDetails();
        bounded.setExpire(NOW.plusSeconds(86400));
        when(this.repository.findPaymentMethods(this.operator)).thenReturn(Flux.just(method(bounded, true)));

        assertThat(reconciler(BillingMode.SAAS, "operator").reconcile().block()).containsExactly("operator");
    }

    @Test
    @DisplayName("tenant absent, self-hosted, empty list, non-leader replica: nothing")
    void noop() {
        assertThat(reconciler(BillingMode.SAAS, "absent").reconcile().block()).isEmpty();
        assertThat(reconciler(BillingMode.SELF_HOSTED, "operator").reconcile().block()).isEmpty();
        assertThat(reconciler(BillingMode.SAAS, "").reconcile().block()).isEmpty();
        this.leader.set(false);
        assertThat(reconciler(BillingMode.SAAS, "operator").reconcile().block()).isEmpty();
        verify(this.repository, never()).createPaymentMethod(any(), any());
    }

    @Test
    @DisplayName("a failing tenant does not stop the following ones")
    void failureIsolated() {
        Tenant other = tenant("other");
        when(this.tenants.findTenantById("other")).thenReturn(Mono.just(other));
        when(this.repository.findPaymentMethods(this.operator)).thenReturn(Flux.error(new IllegalStateException("base")));
        when(this.repository.findPaymentMethods(other)).thenReturn(Flux.empty());

        List<String> created = reconciler(BillingMode.SAAS, "operator,other").reconcile().block();
        assertThat(created).containsExactly("other");
    }

    @Test
    @DisplayName("the list: commas, spaces, duplicates")
    void parse() {
        Set<String> ids = UnlimitedTrialReconciler.parse(" operator , acme,,operator ");
        assertThat(ids).isEqualTo(new LinkedHashSet<>(List.of("operator", "acme")));
        assertThat(UnlimitedTrialReconciler.parse(null)).isEmpty();
        assertThat(UnlimitedTrialReconciler.parse("  ")).isEmpty();
    }
}
