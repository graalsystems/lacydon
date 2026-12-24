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
 * Automatic monthly invoices (ADR 0089, workstream 3), with an injected clock: not before the 1st at 2 a.m. UTC,
 * the PREVIOUS month only, subscribed tenants only, never two invoices for a tenant and a month (already issued,
 * issued elsewhere in the meantime, pass replayed), no €0 invoice, leader only, nothing in {@code self-hosted}.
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
    /** The (tenant, month) pairs already invoiced, as the database would see them. */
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
                return Mono.empty(); // call from a Mockito re-stub (when(...) on the matchers), not from the issuer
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
    @DisplayName("the month due: the previous one, from the 1st at 00:00 UTC + delay; nothing before")
    void dueMonth() {
        Duration twoHours = Duration.ofHours(2);
        assertThat(MonthlyInvoiceIssuer.due(Instant.parse("2026-10-01T01:59:59Z"), twoHours)).isEmpty();
        assertThat(MonthlyInvoiceIssuer.due(Instant.parse("2026-10-01T00:15:00Z"), twoHours)).as("after closing, before the delay").isEmpty();
        assertThat(MonthlyInvoiceIssuer.due(Instant.parse("2026-10-01T02:00:00Z"), twoHours)).contains(SEPTEMBER);
        assertThat(MonthlyInvoiceIssuer.due(Instant.parse("2026-10-31T23:59:59Z"), twoHours)).contains(SEPTEMBER);
        assertThat(MonthlyInvoiceIssuer.due(Instant.parse("2027-01-01T03:00:00Z"), twoHours)).contains(YearMonth.of(2026, 12));
        assertThat(MonthlyInvoiceIssuer.due(Instant.parse("2026-10-01T00:00:00Z"), Duration.ZERO)).contains(SEPTEMBER);
    }

    @Test
    @DisplayName("not before the 1st at 02:00 UTC: the 01:59 pass issues nothing and does not even read the tenants")
    void notBeforeTwoAmOnTheFirst() {
        this.now.set(Instant.parse("2026-10-01T01:59:00Z"));
        MonthlyInvoiceIssuer.Pass pass = issuer(BillingMode.SAAS, true).issue(this.now.get()).block();
        assertThat(pass).isEqualTo(MonthlyInvoiceIssuer.Pass.NONE);
        verify(this.tenants, never()).findTenants();
        verify(this.invoices, never()).issueMonthlyInvoice(any(), any());
    }

    @Test
    @DisplayName("at 02:00: the September invoice for the only subscribed tenant (neither cancelled nor without a subscription)")
    void issuesForSubscribedTenantsOnly() {
        MonthlyInvoiceIssuer.Pass pass = issuer(BillingMode.SAAS, true).issue(this.now.get()).block();
        assertThat(pass).isEqualTo(new MonthlyInvoiceIssuer.Pass(SEPTEMBER, 1, 0, 0));
        verify(this.invoices).issueMonthlyInvoice(this.subscribed, SEPTEMBER);
        verify(this.invoices, never()).issueMonthlyInvoice(eq(this.cancelled), any());
        verify(this.invoices, never()).issueMonthlyInvoice(eq(this.prospect), any());
        assertThat(count(MonthlyInvoiceIssuer.ISSUED)).isEqualTo(1);
    }

    @Test
    @DisplayName("a single pass per month: replayed at 02:15, then on the 15th, nothing; the next month, October")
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
    @DisplayName("idempotent: another issuer (restart, other replica) does not reissue an already invoiced month, even a cancelled one")
    void neverTwiceForTheSameTenantAndMonth() {
        issuer(BillingMode.SAAS, true).issue(this.now.get()).block();
        // A NEW instance: nothing in memory, the database says "already invoiced".
        MonthlyInvoiceIssuer.Pass again = issuer(BillingMode.SAAS, true).issue(this.now.get()).block();
        assertThat(again).isEqualTo(new MonthlyInvoiceIssuer.Pass(SEPTEMBER, 0, 1, 0));
        verify(this.invoices, times(1)).issueMonthlyInvoice(any(), any());
        verify(this.repository, times(2)).anyInvoiceForPeriod(this.subscribed, SEPTEMBER_START);
    }

    @Test
    @DisplayName("issued elsewhere between the check and the write (INVOICE_ALREADY_EXISTS, unique index): skipped, not failed")
    void aConcurrentIssueIsSkipped() {
        when(this.invoices.issueMonthlyInvoice(any(), any()))
                .thenReturn(Mono.error(StandardErrorCodes.INVOICE_ALREADY_EXISTS.wrapAsException("energie/2026-09-01")));
        MonthlyInvoiceIssuer.Pass pass = issuer(BillingMode.SAAS, true).issue(this.now.get()).block();
        assertThat(pass).isEqualTo(new MonthlyInvoiceIssuer.Pass(SEPTEMBER, 0, 1, 0));
        assertThat(count(MonthlyInvoiceIssuer.SKIPPED)).isEqualTo(1);
    }

    @Test
    @DisplayName("nothing to invoice (no usage or no price): no €0 invoice, skipped")
    void nothingToInvoiceIsSkipped() {
        when(this.invoices.issueMonthlyInvoice(any(), any())).thenReturn(Mono.empty());
        MonthlyInvoiceIssuer.Pass pass = issuer(BillingMode.SAAS, true).issue(this.now.get()).block();
        assertThat(pass).isEqualTo(new MonthlyInvoiceIssuer.Pass(SEPTEMBER, 0, 1, 0));
    }

    @Test
    @DisplayName("a failure: counted as failed, does not stop the others, and the pass is retried on the next tick")
    void aFailureIsRetried() {
        Tenant other = tenant("other");
        when(this.tenants.findTenants()).thenReturn(Flux.just(this.subscribed, other));
        when(this.subscriptions.findSubscriptions(other)).thenReturn(Flux.just(subscription("active")));
        when(this.invoices.issueMonthlyInvoice(eq(this.subscribed), any())).thenReturn(Mono.error(new IllegalStateException("base unavailable")));
        when(this.invoices.issueMonthlyInvoice(eq(other), any())).thenReturn(Mono.just(invoice("GS7")));

        MonthlyInvoiceIssuer issuer = issuer(BillingMode.SAAS, true);
        assertThat(issuer.issue(this.now.get()).block()).isEqualTo(new MonthlyInvoiceIssuer.Pass(SEPTEMBER, 1, 0, 1));
        assertThat(count(MonthlyInvoiceIssuer.FAILED)).isEqualTo(1);

        // Next tick: the database answers; "other" is already invoiced (skipped), "energie" is issued.
        this.invoiced.add("other@" + SEPTEMBER_START);
        when(this.invoices.issueMonthlyInvoice(eq(this.subscribed), any())).thenReturn(Mono.just(invoice("GS8")));
        assertThat(issuer.issue(Instant.parse("2026-10-01T02:15:00Z")).block()).isEqualTo(new MonthlyInvoiceIssuer.Pass(SEPTEMBER, 1, 1, 0));
        assertThat(issuer.issue(Instant.parse("2026-10-01T02:30:00Z")).block()).as("complete pass: nothing left").isEqualTo(MonthlyInvoiceIssuer.Pass.NONE);
    }

    @Test
    @DisplayName("leader only: a follower replica issues nothing")
    void leaderOnly() {
        this.leader.set(false);
        assertThat(issuer(BillingMode.SAAS, true).issue(this.now.get()).block()).isEqualTo(MonthlyInvoiceIssuer.Pass.NONE);
        verify(this.tenants, never()).findTenants();
    }

    @Test
    @DisplayName("self-hosted: nothing, even with the flag true; saas turned off by the flag: nothing; and the loop does not start")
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
    @DisplayName("active subscription: status empty or 'active'; any other status does not call for an invoice")
    void activeSubscription() {
        assertThat(MonthlyInvoiceIssuer.isActive(subscription(null))).isTrue();
        assertThat(MonthlyInvoiceIssuer.isActive(subscription(" "))).isTrue();
        assertThat(MonthlyInvoiceIssuer.isActive(subscription("ACTIVE"))).isTrue();
        assertThat(MonthlyInvoiceIssuer.isActive(subscription("CANCELLED"))).isFalse();
        assertThat(MonthlyInvoiceIssuer.isActive(subscription("suspended"))).isFalse();
        assertThat(Optional.of(MonthlyInvoiceIssuer.Pass.NONE).map(MonthlyInvoiceIssuer.Pass::month)).isEmpty();
    }
}
