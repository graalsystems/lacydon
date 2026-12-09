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
 * Les locataires de {@code graal.billing.unlimited-trial-tenants} reçoivent un essai sans fin, favori, une seule fois
 * (2026-11-08, tenant {@code operateur}).
 */
class UnlimitedTrialReconcilerTest {

    private static final Instant NOW = Instant.parse("2026-11-08T20:00:00Z");

    private final LocalPaymentMethodRepositoryAdapter repository = mock(LocalPaymentMethodRepositoryAdapter.class);
    private final TenantRegistryAdapter tenants = mock(TenantRegistryAdapter.class);
    private final AtomicBoolean leader = new AtomicBoolean(true);
    private final Tenant operateur = tenant("operateur");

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
        when(this.tenants.findTenantById("operateur")).thenReturn(Mono.just(this.operateur));
        when(this.tenants.findTenantById("absent")).thenReturn(Mono.empty());
        when(this.repository.createPaymentMethod(any(), any())).thenAnswer(i -> Mono.just(i.getArgument(1)));
        when(this.repository.updateFavoritePaymentMethod(any(), any())).thenReturn(Mono.empty());
    }

    @Test
    @DisplayName("sans moyen de paiement : un essai sans fin, favori, posé par la plateforme")
    void createsUnlimitedTrial() {
        when(this.repository.findPaymentMethods(this.operateur)).thenReturn(Flux.empty());

        assertThat(reconciler(BillingMode.SAAS, "operateur").reconcile().block()).containsExactly("operateur");

        ArgumentCaptor<PaymentMethod> created = ArgumentCaptor.forClass(PaymentMethod.class);
        verify(this.repository).createPaymentMethod(eq(this.operateur), created.capture());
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
        verify(this.repository).updateFavoritePaymentMethod(this.operateur, pm);
    }

    @Test
    @DisplayName("une carte déjà favorite : l'essai sans fin est ajouté et devient le favori")
    void addsBesideOtherMethods() {
        when(this.repository.findPaymentMethods(this.operateur))
                .thenReturn(Flux.just(method(new graal.systems.core.CreditCardDetails(), true)));

        assertThat(reconciler(BillingMode.SAAS, "operateur").reconcile().block()).containsExactly("operateur");
        verify(this.repository).updateFavoritePaymentMethod(eq(this.operateur), any());
    }

    @Test
    @DisplayName("idempotent : un essai sans fin présent n'est ni recréé ni remis en favori")
    void idempotent() {
        TrialDetails unlimited = new TrialDetails();
        unlimited.setUnlimited(true);
        when(this.repository.findPaymentMethods(this.operateur)).thenReturn(Flux.just(method(unlimited, false)));

        assertThat(reconciler(BillingMode.SAAS, "operateur").reconcile().block()).isEmpty();
        verify(this.repository, never()).createPaymentMethod(any(), any());
        verify(this.repository, never()).updateFavoritePaymentMethod(any(), any());
    }

    @Test
    @DisplayName("un essai BORNÉ ne compte pas : l'essai sans fin est ajouté")
    void boundedTrialDoesNotCount() {
        TrialDetails bounded = new TrialDetails();
        bounded.setExpire(NOW.plusSeconds(86400));
        when(this.repository.findPaymentMethods(this.operateur)).thenReturn(Flux.just(method(bounded, true)));

        assertThat(reconciler(BillingMode.SAAS, "operateur").reconcile().block()).containsExactly("operateur");
    }

    @Test
    @DisplayName("locataire absent, self-hosted, liste vide, réplique non leader : rien")
    void noop() {
        assertThat(reconciler(BillingMode.SAAS, "absent").reconcile().block()).isEmpty();
        assertThat(reconciler(BillingMode.SELF_HOSTED, "operateur").reconcile().block()).isEmpty();
        assertThat(reconciler(BillingMode.SAAS, "").reconcile().block()).isEmpty();
        this.leader.set(false);
        assertThat(reconciler(BillingMode.SAAS, "operateur").reconcile().block()).isEmpty();
        verify(this.repository, never()).createPaymentMethod(any(), any());
    }

    @Test
    @DisplayName("un locataire en échec n'arrête pas les suivants")
    void failureIsolated() {
        Tenant other = tenant("autre");
        when(this.tenants.findTenantById("autre")).thenReturn(Mono.just(other));
        when(this.repository.findPaymentMethods(this.operateur)).thenReturn(Flux.error(new IllegalStateException("base")));
        when(this.repository.findPaymentMethods(other)).thenReturn(Flux.empty());

        List<String> created = reconciler(BillingMode.SAAS, "operateur,autre").reconcile().block();
        assertThat(created).containsExactly("autre");
    }

    @Test
    @DisplayName("la liste : virgules, espaces, doublons")
    void parse() {
        Set<String> ids = UnlimitedTrialReconciler.parse(" operateur , acme,,operateur ");
        assertThat(ids).isEqualTo(new LinkedHashSet<>(List.of("operateur", "acme")));
        assertThat(UnlimitedTrialReconciler.parse(null)).isEmpty();
        assertThat(UnlimitedTrialReconciler.parse("  ")).isEmpty();
    }
}
