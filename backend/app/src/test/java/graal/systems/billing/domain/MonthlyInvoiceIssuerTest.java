package graal.systems.billing.domain;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.billing.BillingMode;
import graal.systems.billing.Invoice;
import graal.systems.billing.StandardErrorCodes;
import graal.systems.billing.Subscription;
import graal.systems.billing.adapter.InvoiceRepositoryAdapter;
import graal.systems.billing.adapter.SubscriptionRepositoryAdapter;
import graal.systems.billing.adapter.TenantRegistryAdapter;
import graal.systems.core.Tenant;
import graal.systems.core.metrics.GraalMeter;
import graal.systems.jdbc.cluster.LeaderElection;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.time.YearMonth;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Les factures mensuelles automatiques (ADR 0089, chantier 3), en horloge injectée : pas avant le 1er à 2 h UTC, le mois
 * PRÉCÉDENT seulement, les locataires souscrits seulement, jamais deux factures pour un locataire et un mois (déjà émise,
 * émise ailleurs entre-temps, passage rejoué), pas de facture à 0 €, leader seulement, rien en {@code self-hosted}.
 */
class MonthlyInvoiceIssuerTest {

    static final YearMonth SEPTEMBER = YearMonth.of(2026, 9);
    static final Instant SEPTEMBER_START = Instant.parse("2026-09-01T00:00:00Z");

    private final InvoiceManager invoices = mock(InvoiceManager.class);
    private final InvoiceRepositoryAdapter repository = mock(InvoiceRepositoryAdapter.class);
    private final SubscriptionRepositoryAdapter subscriptions = mock(SubscriptionRepositoryAdapter.class);
    private final TenantRegistryAdapter tenants = mock(TenantRegistryAdapter.class);
    private final AtomicBoolean leader = new AtomicBoolean(true);
    private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-10-01T02:00:00Z"));
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    /** Les (locataire, mois) déjà facturés, comme la base les verrait. */
    private final Set<String> invoiced = new HashSet<>();

    private final Tenant subscribed = tenant("energie");
    private final Tenant cancelled = tenant("resilie");
    private final Tenant prospect = tenant("prospect");

    private static Tenant tenant(String id) {
        Tenant tenant = new Tenant();
        tenant.setId(id);
        return tenant;
    }

    private static Subscription subscription(String status) {
        Subscription subscription = new Subscription();
        subscription.setStatus(status);
        return subscription;
    }

    private static Invoice invoice(String id) {
        Invoice invoice = new Invoice();
        invoice.setId(id);
        return invoice;
    }

    private final LeaderElection election = new LeaderElection() {
        @Override
        public boolean isLeader() {
            return MonthlyInvoiceIssuerTest.this.leader.get();
        }

        @Override
        public Flux<Boolean> leadership() {
            return Flux.just(isLeader());
        }
    };

    private MonthlyInvoiceIssuer issuer(BillingMode mode, boolean enabled) {
        return new MonthlyInvoiceIssuer(this.invoices, this.repository, this.subscriptions, this.tenants, mode, this.election,
                this.now::get, this.registry, enabled, Duration.ofHours(2), Duration.ofMinutes(15), "");
    }

    @BeforeEach
    void before() {
        when(this.tenants.findTenants()).thenReturn(Flux.just(this.subscribed, this.cancelled, this.prospect));
        when(this.subscriptions.findSubscriptions(this.subscribed)).thenReturn(Flux.just(subscription(null)));
        when(this.subscriptions.findSubscriptions(this.cancelled)).thenReturn(Flux.just(subscription("CANCELLED")));
        when(this.subscriptions.findSubscriptions(this.prospect)).thenReturn(Flux.empty());
        when(this.repository.anyInvoiceForPeriod(any(), any())).thenAnswer(a ->
                Mono.just(this.invoiced.contains(((Tenant) a.getArgument(0)).getId() + "@" + a.getArgument(1))));
        when(this.invoices.issueMonthlyInvoice(any(), any())).thenAnswer(a -> {
            Tenant tenant = a.getArgument(0);
            YearMonth month = a.getArgument(1);
            if (tenant == null || month == null) {
                return Mono.empty(); // appel d'un re-stub Mockito (when(...) sur les matchers), pas de l'émetteur
            }
            this.invoiced.add(tenant.getId() + "@" + month.atDay(1).atStartOfDay().toInstant(java.time.ZoneOffset.UTC));
            return Mono.just(invoice("GS" + this.invoiced.size()));
        });
    }

    private double count(String outcome) {
        var counter = this.registry.find(GraalMeter.BILLING_MONTHLY_INVOICES.meterName()).tag("outcome", outcome).counter();
        return counter == null ? 0 : counter.count();
    }

    @Test
    @DisplayName("le mois dû : le précédent, à partir du 1er à 0 h UTC + délai ; rien avant")
    void dueMonth() {
        Duration twoHours = Duration.ofHours(2);
        assertThat(MonthlyInvoiceIssuer.due(Instant.parse("2026-10-01T01:59:59Z"), twoHours)).isEmpty();
        assertThat(MonthlyInvoiceIssuer.due(Instant.parse("2026-10-01T00:15:00Z"), twoHours)).as("après la clôture, avant le délai").isEmpty();
        assertThat(MonthlyInvoiceIssuer.due(Instant.parse("2026-10-01T02:00:00Z"), twoHours)).contains(SEPTEMBER);
        assertThat(MonthlyInvoiceIssuer.due(Instant.parse("2026-10-31T23:59:59Z"), twoHours)).contains(SEPTEMBER);
        assertThat(MonthlyInvoiceIssuer.due(Instant.parse("2027-01-01T03:00:00Z"), twoHours)).contains(YearMonth.of(2026, 12));
        assertThat(MonthlyInvoiceIssuer.due(Instant.parse("2026-10-01T00:00:00Z"), Duration.ZERO)).contains(SEPTEMBER);
    }

    @Test
    @DisplayName("pas avant le 1er à 2 h UTC : le passage de 1 h 59 n'émet rien et ne lit même pas les locataires")
    void notBeforeTwoAmOnTheFirst() {
        this.now.set(Instant.parse("2026-10-01T01:59:00Z"));
        MonthlyInvoiceIssuer.Pass pass = issuer(BillingMode.SAAS, true).issue(this.now.get()).block();
        assertThat(pass).isEqualTo(MonthlyInvoiceIssuer.Pass.NONE);
        verify(this.tenants, never()).findTenants();
        verify(this.invoices, never()).issueMonthlyInvoice(any(), any());
    }

    @Test
    @DisplayName("à 2 h : la facture de septembre pour le seul locataire souscrit (ni résilié, ni sans souscription)")
    void issuesForSubscribedTenantsOnly() {
        MonthlyInvoiceIssuer.Pass pass = issuer(BillingMode.SAAS, true).issue(this.now.get()).block();
        assertThat(pass).isEqualTo(new MonthlyInvoiceIssuer.Pass(SEPTEMBER, 1, 0, 0));
        verify(this.invoices).issueMonthlyInvoice(this.subscribed, SEPTEMBER);
        verify(this.invoices, never()).issueMonthlyInvoice(eq(this.cancelled), any());
        verify(this.invoices, never()).issueMonthlyInvoice(eq(this.prospect), any());
        assertThat(count(MonthlyInvoiceIssuer.ISSUED)).isEqualTo(1);
    }

    @Test
    @DisplayName("un seul passage par mois : rejoué à 2 h 15, puis le 15, rien ; le mois suivant, octobre")
    void onePassPerMonth() {
        MonthlyInvoiceIssuer issuer = issuer(BillingMode.SAAS, true);
        issuer.issue(this.now.get()).block();
        assertThat(issuer.issue(Instant.parse("2026-10-01T02:15:00Z")).block()).isEqualTo(MonthlyInvoiceIssuer.Pass.NONE);
        assertThat(issuer.issue(Instant.parse("2026-10-15T12:00:00Z")).block()).isEqualTo(MonthlyInvoiceIssuer.Pass.NONE);
        verify(this.invoices, times(1)).issueMonthlyInvoice(any(), any());

        assertThat(issuer.issue(Instant.parse("2026-11-01T02:00:00Z")).block())
                .isEqualTo(new MonthlyInvoiceIssuer.Pass(YearMonth.of(2026, 10), 1, 0, 0));
        verify(this.invoices).issueMonthlyInvoice(this.subscribed, YearMonth.of(2026, 10));
    }

    @Test
    @DisplayName("idempotent : un autre émetteur (redémarrage, autre réplique) ne réémet pas un mois déjà facturé, même annulé")
    void neverTwiceForTheSameTenantAndMonth() {
        issuer(BillingMode.SAAS, true).issue(this.now.get()).block();
        // Une NOUVELLE instance : rien en mémoire, la base dit « déjà facturé ».
        MonthlyInvoiceIssuer.Pass again = issuer(BillingMode.SAAS, true).issue(this.now.get()).block();
        assertThat(again).isEqualTo(new MonthlyInvoiceIssuer.Pass(SEPTEMBER, 0, 1, 0));
        verify(this.invoices, times(1)).issueMonthlyInvoice(any(), any());
        verify(this.repository, times(2)).anyInvoiceForPeriod(this.subscribed, SEPTEMBER_START);
    }

    @Test
    @DisplayName("émise ailleurs entre la vérification et l'écriture (INVOICE_ALREADY_EXISTS, index unique) : sautée, pas en échec")
    void aConcurrentIssueIsSkipped() {
        when(this.invoices.issueMonthlyInvoice(any(), any()))
                .thenReturn(Mono.error(StandardErrorCodes.INVOICE_ALREADY_EXISTS.wrapAsException("energie/2026-09-01")));
        MonthlyInvoiceIssuer.Pass pass = issuer(BillingMode.SAAS, true).issue(this.now.get()).block();
        assertThat(pass).isEqualTo(new MonthlyInvoiceIssuer.Pass(SEPTEMBER, 0, 1, 0));
        assertThat(count(MonthlyInvoiceIssuer.SKIPPED)).isEqualTo(1);
    }

    @Test
    @DisplayName("rien à facturer (aucun usage ou aucun prix) : pas de facture à 0 €, sautée")
    void nothingToInvoiceIsSkipped() {
        when(this.invoices.issueMonthlyInvoice(any(), any())).thenReturn(Mono.empty());
        MonthlyInvoiceIssuer.Pass pass = issuer(BillingMode.SAAS, true).issue(this.now.get()).block();
        assertThat(pass).isEqualTo(new MonthlyInvoiceIssuer.Pass(SEPTEMBER, 0, 1, 0));
    }

    @Test
    @DisplayName("un échec : compté failed, n'arrête pas les autres, et le passage est repris au tic suivant")
    void aFailureIsRetried() {
        Tenant other = tenant("autre");
        when(this.tenants.findTenants()).thenReturn(Flux.just(this.subscribed, other));
        when(this.subscriptions.findSubscriptions(other)).thenReturn(Flux.just(subscription("active")));
        when(this.invoices.issueMonthlyInvoice(eq(this.subscribed), any())).thenReturn(Mono.error(new IllegalStateException("base indisponible")));
        when(this.invoices.issueMonthlyInvoice(eq(other), any())).thenReturn(Mono.just(invoice("GS7")));

        MonthlyInvoiceIssuer issuer = issuer(BillingMode.SAAS, true);
        assertThat(issuer.issue(this.now.get()).block()).isEqualTo(new MonthlyInvoiceIssuer.Pass(SEPTEMBER, 1, 0, 1));
        assertThat(count(MonthlyInvoiceIssuer.FAILED)).isEqualTo(1);

        // Tic suivant : la base répond ; « autre » est déjà facturé (sauté), « energie » est émise.
        this.invoiced.add("autre@" + SEPTEMBER_START);
        when(this.invoices.issueMonthlyInvoice(eq(this.subscribed), any())).thenReturn(Mono.just(invoice("GS8")));
        assertThat(issuer.issue(Instant.parse("2026-10-01T02:15:00Z")).block()).isEqualTo(new MonthlyInvoiceIssuer.Pass(SEPTEMBER, 1, 1, 0));
        assertThat(issuer.issue(Instant.parse("2026-10-01T02:30:00Z")).block()).as("passage complet : plus rien").isEqualTo(MonthlyInvoiceIssuer.Pass.NONE);
    }

    @Test
    @DisplayName("leader seulement : une réplique suiveuse n'émet rien")
    void leaderOnly() {
        this.leader.set(false);
        assertThat(issuer(BillingMode.SAAS, true).issue(this.now.get()).block()).isEqualTo(MonthlyInvoiceIssuer.Pass.NONE);
        verify(this.tenants, never()).findTenants();
    }

    @Test
    @DisplayName("self-hosted : rien, même avec le drapeau vrai ; saas coupé par le drapeau : rien ; et la boucle ne démarre pas")
    void selfHostedOrDisabledDoesNothing() {
        MonthlyInvoiceIssuer selfHosted = issuer(BillingMode.SELF_HOSTED, true);
        assertThat(selfHosted.issue(this.now.get()).block()).isEqualTo(MonthlyInvoiceIssuer.Pass.NONE);
        selfHosted.start();
        assertThat(selfHosted.isRunning()).isFalse();

        MonthlyInvoiceIssuer disabled = issuer(BillingMode.SAAS, false);
        assertThat(disabled.issue(this.now.get()).block()).isEqualTo(MonthlyInvoiceIssuer.Pass.NONE);
        disabled.start();
        assertThat(disabled.isRunning()).isFalse();
        verify(this.invoices, never()).issueMonthlyInvoice(any(), any());

        MonthlyInvoiceIssuer active = issuer(BillingMode.SAAS, true);
        active.start();
        try {
            assertThat(active.isRunning()).isTrue();
        } finally {
            active.stop();
        }
        assertThat(active.isRunning()).isFalse();
    }

    @Test
    @DisplayName("souscription active : statut vide ou « active » ; tout autre statut n'appelle pas de facture")
    void activeSubscription() {
        assertThat(MonthlyInvoiceIssuer.isActive(subscription(null))).isTrue();
        assertThat(MonthlyInvoiceIssuer.isActive(subscription(" "))).isTrue();
        assertThat(MonthlyInvoiceIssuer.isActive(subscription("ACTIVE"))).isTrue();
        assertThat(MonthlyInvoiceIssuer.isActive(subscription("CANCELLED"))).isFalse();
        assertThat(MonthlyInvoiceIssuer.isActive(subscription("suspended"))).isFalse();
        assertThat(Optional.of(MonthlyInvoiceIssuer.Pass.NONE).map(MonthlyInvoiceIssuer.Pass::month)).isEmpty();
    }
}
