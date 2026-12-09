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
 * Les factures MENSUELLES automatiques du mode {@code saas} (ADR 0089, chantier 3).
 *
 * <p>Toutes les {@code interval} (15 min), la réplique LEADER (même élection que {@code UsagePeriodCloser} et
 * {@code WorkspaceIdleSweeper}) regarde si le mois précédent est facturable : il l'est à partir du 1er du mois courant
 * à 0 h UTC + {@code delay} (2 h par défaut). Ce délai laisse passer la clôture des périodes d'usage
 * ({@code UsagePeriodCloser} clôt au 1er 0 h UTC et balaie toutes les 15 min : l'usage des endpoints, espaces, flux et
 * entrepôts qui tournaient au changement de mois est écrit avant que la facture ne le lise). Seul le mois PRÉCÉDENT est
 * émis, pendant le mois courant : pas de rattrapage des mois plus anciens.</p>
 *
 * <p>Pour chaque locataire ayant une souscription ACTIVE ({@link #isActive} : statut vide ou {@code active} — le code
 * n'en pose jamais d'autre aujourd'hui, l'inscription crée la souscription sans statut), la facture du mois passe par
 * {@link InvoiceManager#issueMonthlyInvoice} : le chemin de {@code POST /invoices?month=}, sous l'identité système.</p>
 *
 * <h2>Idempotence : jamais deux factures pour un locataire et un mois</h2>
 * <ol>
 *   <li>un mois qui a DÉJÀ une facture, même annulée par un avoir, est sauté
 *       ({@link InvoiceRepositoryAdapter#anyInvoiceForPeriod}) — la réémission d'un mois annulé reste un geste de
 *       l'administrateur ;</li>
 *   <li>{@code InvoiceManager} refuse une seconde facture non annulée du mois (400 {@code INVOICE_ALREADY_EXISTS}), et
 *       l'index unique {@code invoice_tenant_period_unique} la refuse dans la base, contre deux émissions concurrentes
 *       (deux répliques pendant la fenêtre de l'élection, ou l'émission et un {@code POST /invoices} simultanés) :
 *       compté {@code skipped} ;</li>
 *   <li>un passage COMPLET (aucun échec) n'est pas rejoué dans le mois par la même réplique ; un échec sur un locataire
 *       n'arrête pas les autres, et le passage est repris au tic suivant (les locataires déjà facturés sont sautés par
 *       1 et 2).</li>
 * </ol>
 *
 * <p>Rien à facturer (aucun usage, aucun prix pour ce qui a été consommé, ou un total nul) : aucune facture à 0 €,
 * aucun numéro tiré ({@code skipped}). En {@code self-hosted}, le composant ne fait rien : l'éditeur ne facture pas
 * depuis une installation client. {@code graal.billing.invoices.auto.enabled=false} le coupe en {@code saas}.</p>
 *
 * <p>Journal INFO par facture émise ; compteur {@code graal.billing.monthly.invoices{outcome}}
 * ({@code issued}, {@code skipped}, {@code failed}), un par locataire souscrit et par passage.</p>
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
    /** Le dernier mois dont un passage s'est terminé SANS échec sur cette réplique. */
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

    /** Actif : mode {@code saas}, drapeau vrai, intervalle positif. */
    boolean active() {
        return this.mode.isSaas() && this.enabled && this.interval != null && !this.interval.isZero() && !this.interval.isNegative();
    }

    /** Le mois à facturer à {@code now} : le mois précédent, à partir du 1er 0 h UTC + {@code delay} ; vide avant. */
    static Optional<YearMonth> due(Instant now, Duration delay) {
        YearMonth current = YearMonth.from(now.atOffset(ZoneOffset.UTC));
        Instant opens = current.atDay(1).atStartOfDay().toInstant(ZoneOffset.UTC).plus(delay);
        return now.isBefore(opens) ? Optional.empty() : Optional.of(current.minusMonths(1));
    }

    /** Une souscription qui appelle une facture : statut vide ou {@code active} (casse ignorée). */
    static boolean isActive(Subscription subscription) {
        String status = subscription.getStatus();
        return status == null || status.isBlank() || "active".equalsIgnoreCase(status.trim());
    }

    /** Le bilan d'un passage. */
    record Pass(YearMonth month, long issued, long skipped, long failed) {
        static final Pass NONE = new Pass(null, 0, 0, 0);
    }

    /** Un passage à {@code now}. Rien hors du leader, hors {@code saas}, avant l'heure, ou si le mois est déjà fait. */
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
                            log.error("facture mensuelle automatique de {} pour {} : échec, reprise au prochain passage", month, tenant.getId(), e);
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
                    log.info("factures mensuelles automatiques de {} : {} émise(s), {} sautée(s), {} en échec", month,
                            pass.issued(), pass.skipped(), pass.failed());
                });
    }

    /**
     * Un locataire : vide s'il n'a pas de souscription active (aucun compteur), sinon {@code issued} ou {@code skipped}.
     * Les erreurs autres que le doublon remontent (comptées {@code failed} par l'appelant).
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
                                    log.debug("facture de {} déjà émise pour {} : sautée", month, tenant.getId());
                                    return Mono.just(SKIPPED);
                                }
                                return this.invoices.issueMonthlyInvoice(tenant, month)
                                        .map(invoice -> issued(tenant, month, invoice))
                                        .defaultIfEmpty(SKIPPED)
                                        .onErrorResume(MonthlyInvoiceIssuer::alreadyExists, e -> {
                                            log.info("facture de {} pour {} émise entre-temps ailleurs : sautée", month, tenant.getId());
                                            return Mono.just(SKIPPED);
                                        });
                            });
                });
    }

    private static String issued(Tenant tenant, YearMonth month, Invoice invoice) {
        log.info("facture mensuelle automatique {} émise pour {} ({}, total {})", invoice.getId(), tenant.getId(), month, invoice.getTotal());
        return ISSUED;
    }

    static boolean alreadyExists(Throwable error) {
        return error instanceof InternalException internal && internal.getError() != null
                && StandardErrorCodes.INVOICE_ALREADY_EXISTS.getCode().equals(internal.getError().getCode());
    }

    @Override
    public void start() {
        if (!this.mode.isSaas()) {
            log.info("factures mensuelles automatiques : sans objet en {} (ADR 0089)", this.mode);
            return;
        }
        if (!active()) {
            log.info("factures mensuelles automatiques : coupées (graal.billing.invoices.auto.enabled={}, interval={})", this.enabled, this.interval);
            return;
        }
        log.info("factures mensuelles automatiques : le mois clos, à partir du 1er 0 h UTC + {}, balayage toutes les {} (leader seulement)",
                this.delay, this.interval);
        this.loop = Flux.interval(this.interval, this.interval, Schedulers.boundedElastic())
                .onBackpressureDrop()
                .concatMap(t -> issue(this.instantFactory.now())
                        .onErrorResume(e -> {
                            log.error("factures mensuelles automatiques : passage en échec", e);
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
