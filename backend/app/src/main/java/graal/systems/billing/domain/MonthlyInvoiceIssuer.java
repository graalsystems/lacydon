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
import graal.systems.core.InternalException;
import graal.systems.core.SystemAuthentications;
import graal.systems.core.Tenant;
import graal.systems.core.date.InstantFactory;
import graal.systems.core.metrics.GraalMeter;
import graal.systems.jdbc.cluster.LeaderElection;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Service;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.Optional;

/**
 * The automatic MONTHLY invoices of {@code saas} mode (ADR 0089, workstream 3).
 *
 * <p>Every {@code interval} (15 min), the LEADER replica (same election as {@code UsagePeriodCloser} and
 * {@code WorkspaceIdleSweeper}) checks whether the previous month can be billed: it can from the 1st of the
 * current
 * month at 00:00 UTC + {@code delay} (2 h by default). This delay lets the closing of usage periods go through
 * ({@code UsagePeriodCloser} closes at 00:00 UTC on the 1st and sweeps every 15 min: the usage of endpoints,
 * workspaces, streams and warehouses that were running at the month change is written before the invoice reads
 * it).
 * Only the PREVIOUS month is issued, during the current month: no backfill of older months.</p>
 *
 * <p>For each tenant with an ACTIVE subscription ({@link #isActive}: status empty or {@code active} — the code
 * never sets another one today, sign-up creates the subscription without a status), the invoice of the month
 * goes
 * through {@link InvoiceManager#issueMonthlyInvoice}: the path of {@code POST /invoices?month=}, under the
 * system
 * identity.</p>
 *
 * <h2>Idempotency: never two invoices for one tenant and one month</h2>
 * <ol>
 *   <li>a month that ALREADY has an invoice, even canceled by a credit note, is skipped
 *       ({@link InvoiceRepositoryAdapter#anyInvoiceForPeriod}) — reissuing a canceled month remains an action of
 *       the administrator;</li>
 *   <li>{@code InvoiceManager} refuses a second non-canceled invoice for the month (400
 *       {@code INVOICE_ALREADY_EXISTS}), and the unique index {@code invoice_tenant_period_unique} refuses it in
 *       the
 *       database, against two concurrent issues (two replicas during the election window, or the issuing and a
 *       simultaneous {@code POST /invoices}): counted as {@code skipped};</li>
 *   <li>a COMPLETE pass (no failure) is not replayed within the month by the same replica; a failure on one
 *   tenant
 *       does not stop the others, and the pass is resumed at the next tick (tenants already billed are skipped
 *       by
 *       1 and 2).</li>
 * </ol>
 *
 * <p>Nothing to bill (no usage, no price for what was consumed, or a zero total): no €0 invoice,
 * no number drawn ({@code skipped}). In {@code self-hosted}, the component does nothing: the vendor does not
 * bill
 * from a customer installation. {@code graal.billing.invoices.auto.enabled=false} turns it off in {@code
 * saas}.</p>
 *
 * <p>INFO log per issued invoice; counter {@code graal.billing.monthly.invoices{outcome}}
 * ({@code issued}, {@code skipped}, {@code failed}), one per subscribed tenant and per pass.</p>
 */
@Slf4j
@Service
public class MonthlyInvoiceIssuer implements SmartLifecycle {

    static final String ISSUED = "issued";
    static final String SKIPPED = "skipped";
    static final String FAILED = "failed";

    private final InvoiceManager invoices;
    private final InvoiceRepositoryAdapter invoiceRepository;
    private final SubscriptionRepositoryAdapter subscriptions;
    private final TenantRegistryAdapter tenants;
    private final BillingMode mode;
    private final LeaderElection leadership;
    private final InstantFactory instantFactory;
    private final MeterRegistry meterRegistry;
    private final boolean enabled;
    private final Duration delay;
    private final Duration interval;
    private final String issuers;
    /** The last month for which a pass ended WITHOUT failure on this replica. */
    private volatile YearMonth completed;
    private volatile Disposable loop;

    @Autowired
    public MonthlyInvoiceIssuer(InvoiceManager invoices, InvoiceRepositoryAdapter invoiceRepository,
                                SubscriptionRepositoryAdapter subscriptions, TenantRegistryAdapter tenants, BillingMode mode,
                                ObjectProvider<LeaderElection> leadership, InstantFactory instantFactory,
                                ObjectProvider<MeterRegistry> meterRegistry,
                                @Value("${graal.billing.invoices.auto.enabled:true}") boolean enabled,
                                @Value("${graal.billing.invoices.auto.delay:PT2H}") Duration delay,
                                @Value("${graal.billing.invoices.auto.interval:PT15M}") Duration interval,
                                @Value("${keycloak.issuers:}") String issuers) {
        this(invoices, invoiceRepository, subscriptions, tenants, mode, leadership.getIfAvailable(() -> LeaderElection.ALWAYS),
                instantFactory, meterRegistry.getIfAvailable(GraalMeter::noop), enabled, delay, interval, issuers);
    }

    MonthlyInvoiceIssuer(InvoiceManager invoices, InvoiceRepositoryAdapter invoiceRepository, SubscriptionRepositoryAdapter subscriptions,
                         TenantRegistryAdapter tenants, BillingMode mode, LeaderElection leadership, InstantFactory instantFactory,
                         MeterRegistry meterRegistry, boolean enabled, Duration delay, Duration interval, String issuers) {
        this.invoices = invoices;
        this.invoiceRepository = invoiceRepository;
        this.subscriptions = subscriptions;
        this.tenants = tenants;
        this.mode = mode;
        this.leadership = leadership;
        this.instantFactory = instantFactory;
        this.meterRegistry = meterRegistry;
        this.enabled = enabled;
        this.delay = delay == null || delay.isNegative() ? Duration.ZERO : delay;
        this.interval = interval;
        this.issuers = issuers;
    }

    /** Active: {@code saas} mode, flag true, positive interval. */
    boolean active() {
        return this.mode.isSaas() && this.enabled && this.interval != null && !this.interval.isZero() && !this.interval.isNegative();
    }

    /** The month to bill at {@code now}: the previous month, from 00:00 UTC on the 1st + {@code delay}; empty before. */
    static Optional<YearMonth> due(Instant now, Duration delay) {
        YearMonth current = YearMonth.from(now.atOffset(ZoneOffset.UTC));
        Instant opens = current.atDay(1).atStartOfDay().toInstant(ZoneOffset.UTC).plus(delay);
        return now.isBefore(opens) ? Optional.empty() : Optional.of(current.minusMonths(1));
    }

    /** A subscription that calls for an invoice: status empty or {@code active} (case ignored). */
    static boolean isActive(Subscription subscription) {
        String status = subscription.getStatus();
        return status == null || status.isBlank() || "active".equalsIgnoreCase(status.trim());
    }

    /** The report of a pass. */
    record Pass(YearMonth month, long issued, long skipped, long failed) {
        static final Pass NONE = new Pass(null, 0, 0, 0);
    }

    /** A pass at {@code now}. Nothing off the leader, outside {@code saas}, too early, or month already done. */
    Mono<Pass> issue(Instant now) {
        if (!active() || !this.leadership.isLeader()) {
            return Mono.just(Pass.NONE);
        }
        Optional<YearMonth> due = due(now, this.delay);
        if (due.isEmpty() || due.get().equals(this.completed)) {
            return Mono.just(Pass.NONE);
        }
        YearMonth month = due.get();
        Instant start = month.atDay(1).atStartOfDay().toInstant(ZoneOffset.UTC);
        return this.tenants.findTenants()
                .concatMap(tenant -> SystemAuthentications.runAsSystem(forTenant(tenant, month, start), tenant.getId(), this.issuers)
                        .onErrorResume(e -> {
                            log.error("automatic monthly invoice of {} for {}: failed, retried on the next pass", month, tenant.getId(), e);
                            return Mono.just(FAILED);
                        })
                        .doOnNext(outcome -> GraalMeter.BILLING_MONTHLY_INVOICES.counter(this.meterRegistry, outcome).increment()))
                .collectList()
                .map(outcomes -> new Pass(month,
                        outcomes.stream().filter(ISSUED::equals).count(),
                        outcomes.stream().filter(SKIPPED::equals).count(),
                        outcomes.stream().filter(FAILED::equals).count()))
                .doOnNext(pass -> {
                    if (pass.failed() == 0) {
                        this.completed = month;
                    }
                    log.info("automatic monthly invoices of {}: {} issued, {} skipped, {} failed", month,
                            pass.issued(), pass.skipped(), pass.failed());
                });
    }

    /**
     * One tenant: empty if it has no active subscription (no counter), otherwise {@code issued} or {@code skipped}.
     * Errors other than the duplicate propagate (counted {@code failed} by the caller).
     */
    private Mono<String> forTenant(Tenant tenant, YearMonth month, Instant start) {
        return this.subscriptions.findSubscriptions(tenant)
                .any(MonthlyInvoiceIssuer::isActive)
                .flatMap(subscribed -> {
                    if (!subscribed) {
                        return Mono.<String>empty();
                    }
                    return this.invoiceRepository.anyInvoiceForPeriod(tenant, start)
                            .flatMap(exists -> {
                                if (exists) {
                                    log.debug("invoice of {} already issued for {}: skipped", month, tenant.getId());
                                    return Mono.just(SKIPPED);
                                }
                                return this.invoices.issueMonthlyInvoice(tenant, month)
                                        .map(invoice -> issued(tenant, month, invoice))
                                        .defaultIfEmpty(SKIPPED)
                                        .onErrorResume(MonthlyInvoiceIssuer::alreadyExists, e -> {
                                            log.info("invoice of {} for {} issued elsewhere in the meantime: skipped", month, tenant.getId());
                                            return Mono.just(SKIPPED);
                                        });
                            });
                });
    }

    private static String issued(Tenant tenant, YearMonth month, Invoice invoice) {
        log.info("automatic monthly invoice {} issued for {} ({}, total {})", invoice.getId(), tenant.getId(), month, invoice.getTotal());
        return ISSUED;
    }

    static boolean alreadyExists(Throwable error) {
        return error instanceof InternalException internal && internal.getError() != null
                && StandardErrorCodes.INVOICE_ALREADY_EXISTS.getCode().equals(internal.getError().getCode());
    }

    @Override
    public void start() {
        if (!this.mode.isSaas()) {
            log.info("automatic monthly invoices: not applicable in {} (ADR 0089)", this.mode);
            return;
        }
        if (!active()) {
            log.info("automatic monthly invoices: disabled (graal.billing.invoices.auto.enabled={}, interval={})", this.enabled, this.interval);
            return;
        }
        log.info("automatic monthly invoices: the closed month, from the 1st 0:00 UTC + {}, sweep every {} (leader only)",
                this.delay, this.interval);
        this.loop = Flux.interval(this.interval, this.interval, Schedulers.boundedElastic())
                .onBackpressureDrop()
                .concatMap(t -> issue(this.instantFactory.now())
                        .onErrorResume(e -> {
                            log.error("automatic monthly invoices: pass failed", e);
                            return Mono.empty();
                        }), 1)
                .subscribe();
    }

    @Override
    public void stop() {
        Disposable current = this.loop;
        if (current != null) {
            current.dispose();
            this.loop = null;
        }
    }

    @Override
    public boolean isRunning() {
        return this.loop != null && !this.loop.isDisposed();
    }
}
