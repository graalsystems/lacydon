package graal.systems.app.bridge;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.billing.StandardErrorCodes;
import graal.systems.billing.Subscription;
import graal.systems.billing.port.CostManagerInputPort;
import graal.systems.billing.port.PaymentMethodManagerInputPort;
import graal.systems.billing.port.SubscriptionManagerInputPort;
import graal.systems.billing.port.TenantManagerInputPort;
import graal.systems.billing.port.UsageManagerInputPort;
import graal.systems.core.CostStats;
import graal.systems.core.CreditCardDetails;
import graal.systems.core.Details;
import graal.systems.core.InPersonDetails;
import graal.systems.core.PaymentMethod;
import graal.systems.core.PaypalDetails;
import graal.systems.core.SepaDetails;
import graal.systems.core.Tenant;
import graal.systems.core.TrialDetails;
import graal.systems.core.Usage;
import graal.systems.core.date.InstantFactory;
import graal.systems.support.SubscriptionDetails;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The bridges to the <strong>billing</strong> domain: what support creates when a tenant signs
 * up, and what {@code system} consumes during runs (usage, payment method).
 *
 * <h2>What is replaced</h2>
 * <p>{@code support/extensions/remote-billing} and {@code system/extensions/remote-billing}:
 * 5 adapters, 7 methods, to {@code /api/v1/paymentmethods}, {@code /subscriptions},
 * {@code /costs} and {@code /usages} of the same process. {@code createUsage} is called on EVERY
 * {@code complete} event of a run: it was an HTTP self-call per finished run.</p>
 *
 * <h2>Same semantics as the HTTP call</h2>
 * <ul>
 *   <li><strong>Identity</strong>: {@code SubscriptionManager.createSubscription} only accepts
 *       the platform issuer; public sign-up ({@code POST /tickets}, without a user)
 *       only succeeded thanks to the internal token. {@link InternalCall} reproduces it;</li>
 *   <li><strong>Tenant</strong>: re-read by billing's {@link TenantManagerInputPort},
 *       {@code TENANT_NOT_FOUND} if missing;</li>
 *   <li><strong>Absence</strong>: {@code GET /paymentmethods?favorite|random} without a result
 *       answered 200 without a body, which the adapter returned as an empty {@code Mono}: so does the bridge.
 *       A handler error ({@code PAYMENT_VALID_METHOD_NOT_FOUND}) propagates as is;</li>
 *   <li><strong>Usage batch</strong>: one by one, in order; a failure does not stop the
 *       following ones, and the last error is thrown at the end — the loop of the Feign adapter;</li>
 *   <li><strong>Copies</strong>: billing writes into the payment method and the usage it receives;
 *       the caller keeps its own intact ({@link BridgeCopies}).</li>
 * </ul>
 *
 * <h2>Accepted deviations, all toward accuracy</h2>
 * <ul>
 *   <li>Company and contact of a subscription: the generated exchange model lost {@code website},
 *       {@code countryCode} and {@code vatId} (it wrote {@code vat}), and typed {@code city} as a
 *       number — the MapStruct conversion {@code new BigDecimal(city)} therefore threw
 *       {@code NumberFormatException} on any city written in letters, and a company's sign-up
 *       failed. The bridge passes the domain objects, fields included.</li>
 *   <li>{@code findCumulativeCosts}: {@code CostStatsMixin} unwraps the amount
 *       ({@code @JsonUnwrapped}: {@code amount}, {@code currency}) while the exchange model
 *       expected a {@code total} key: the adapter ALWAYS returned an empty {@code Mono}. The
 *       bridge returns the total. The port has no caller ({@code JobManager} injects it without
 *       using it).</li>
 *   <li>{@code deletePaymentMethod}: the adapter returned {@code null} — a
 *       {@code NullPointerException} upon subscription — with no HTTP call behind it, and no
 *       caller; the bridge answered {@code feature_disabled} until 2026-10-19. The method is
 *       REMOVED from the {@code TenantBillingAdapter} port: it did not say which payment method to
 *       delete, had no caller, and deletion is served by
 *       {@code DELETE /paymentmethods/{id}} ({@code PaymentMethodManager.deletePaymentMethodById},
 *       {@code /tenant/admin}, SEPA mandate revoked, favorite protected).</li>
 *   <li>{@code declareSepaMandate} (2026-10-19): a SEPA direct debit declared on the subscription
 *       form is signed by the MANUAL provider when the tenant is created.</li>
 *   <li>The usage returned by {@code createUsage} carries its {@code id}; the exchange model had
 *       none.</li>
 * </ul>
 */
@Slf4j
@Configuration(proxyBeanMethods = false)
public class BillingBridges {

    /** Window of {@code findCumulativeCosts}, taken over from the Feign adapter ({@code // TODO} included). */
    static final int CUMULATIVE_COSTS_DAYS = 3650;

    private final InternalCall internalCall;
    private final TenantManagerInputPort tenants;
    private final PaymentMethodManagerInputPort paymentMethods;
    private final SubscriptionManagerInputPort subscriptions;
    private final CostManagerInputPort costs;
    private final UsageManagerInputPort usages;
    private final InstantFactory instantFactory;

    public BillingBridges(InternalCall internalCall,
                          TenantManagerInputPort tenants,
                          PaymentMethodManagerInputPort paymentMethods,
                          SubscriptionManagerInputPort subscriptions,
                          CostManagerInputPort costs,
                          UsageManagerInputPort usages,
                          InstantFactory instantFactory) {
        this.internalCall = internalCall;
        this.tenants = tenants;
        this.paymentMethods = paymentMethods;
        this.subscriptions = subscriptions;
        this.costs = costs;
        this.usages = usages;
        this.instantFactory = instantFactory;
    }

    // ── The operations, one per REST route formerly called ──────────────────────────────────────

    /**
     * {@code POST /paymentmethods}. The converter of the Feign adapter refused as
     * {@code UNKNOWN} details that are not one of the five known types: refusal kept.
     */
    Mono<Void> createPaymentMethod(Tenant tenant, PaymentMethod paymentMethod) {
        return this.internalCall.as(tenant.getId(), Mono.defer(() -> {
            if (paymentMethod == null) {
                // Empty body: the handler received nothing to create, and answered without doing anything.
                return Mono.empty();
            }
            if (!isKnown(paymentMethod.getDetails())) {
                return Mono.error(StandardErrorCodes.UNKNOWN.wrapAsException());
            }
            PaymentMethod copy = BridgeCopies.copy(paymentMethod);
            // Sign-up is PUBLIC and this bridge acts under the internal identity, which billing treats as
            // the platform administrator: a trial coming from it chooses neither "no limit", nor its
            // expiry date, nor its cap (2026-11-06) — billing sets the defaults for it (30 days, 200 €).
            if (copy.getDetails() instanceof TrialDetails trial) {
                trial.setUnlimited(null);
                trial.setExpire(null);
                trial.setAmount(null);
            }
            return tenant(tenant).flatMap(t -> this.paymentMethods.createPaymentMethod(t, copy));
        }).then());
    }

    /**
     * A SEPA direct debit declared at sign-up (2026-10-19): the manual provider draws the tenant's RUM
     * and signs it ({@code PaymentMethodManager.createPaymentMethodUnderNewMandate}), under
     * the internal identity like {@link #createPaymentMethod}. The IBAN received is in clear text: it is sealed
     * by billing under the tenant's vault, never logged here.
     */
    Mono<Void> declareSepaMandate(Tenant tenant, PaymentMethod paymentMethod, graal.systems.support.SignatureEvidence evidence) {
        return this.internalCall.as(tenant.getId(), Mono.defer(() -> {
            if (paymentMethod == null || !(paymentMethod.getDetails() instanceof SepaDetails)) {
                return Mono.error(StandardErrorCodes.INVALID_PAYMENT_METHOD.wrapAsException("not a SEPA direct debit"));
            }
            graal.systems.billing.MandateEvidence proof = evidence == null
                    ? graal.systems.billing.MandateEvidence.none()
                    : new graal.systems.billing.MandateEvidence(evidence.ip(), evidence.userAgent());
            return tenant(tenant).flatMap(t -> this.paymentMethods.createPaymentMethodUnderNewMandate(t, BridgeCopies.copy(paymentMethod), proof));
        }).then());
    }

    private static boolean isKnown(Details details) {
        return details instanceof InPersonDetails
                || details instanceof TrialDetails
                || details instanceof PaypalDetails
                || details instanceof SepaDetails
                || details instanceof CreditCardDetails;
    }

    /** {@code POST /subscriptions}: a new subscription, company and contact from the sign-up. */
    Mono<Void> createSubscription(Tenant tenant, SubscriptionDetails details) {
        return this.internalCall.as(tenant.getId(), tenant(tenant)
                .flatMap(t -> {
                    Subscription subscription = new Subscription();
                    subscription.setCompany(BridgeCopies.copy(details.getCompany()));
                    subscription.setContact(BridgeCopies.copy(details.getContact()));
                    log.info("Create subscription for tenant {}", t.getId());
                    return this.subscriptions.createSubscription(t, subscription);
                })
                .then());
    }

    /** {@code GET /paymentmethods?favorite|random}. */
    Mono<PaymentMethod> findFavoriteOrRandomValidPaymentMethod(Tenant tenant) {
        return this.internalCall.as(tenant.getId(), tenant(tenant)
                .flatMap(this.paymentMethods::findFavoriteOrRandomValidPaymentMethod));
    }

    /** {@code GET /costs?for=tenant} over ten years. */
    Mono<Double> findCumulativeCosts(Tenant tenant) {
        return this.internalCall.as(tenant.getId(), tenant(tenant)
                .flatMap(t -> {
                    Instant now = this.instantFactory.now();
                    return this.costs.getCostsForTenant(t,
                            now.atOffset(ZoneOffset.UTC).minusDays(CUMULATIVE_COSTS_DAYS).toInstant(),
                            now.atOffset(ZoneOffset.UTC).toInstant());
                })
                .mapNotNull(CostStats::getTotal)
                .map(total -> total.getNumber().doubleValue()));
    }

    /** {@code POST /usages}. */
    Mono<Usage> createUsage(Tenant tenant, Usage usage) {
        log.debug("Create usage {} in memory", usage);
        return this.internalCall.as(tenant.getId(), tenant(tenant)
                // recordUsage, not createUsage: a period's usage keeps its end date (2026-10-26) — the
                // month-end closing, written on the 1st at 0:05, belongs to the month that is ending.
                .flatMap(t -> this.usages.recordUsage(t, BridgeCopies.copy(usage))));
    }

    /** {@code POST /usages} in a loop, like the Feign adapter: see the class javadoc. */
    Mono<List<Usage>> createUsages(Tenant tenant, List<Usage> usages) {
        log.debug("Create usages {} in memory", usages);
        return Mono.defer(() -> {
            AtomicReference<Throwable> last = new AtomicReference<>();
            return Flux.fromIterable(usages)
                    .concatMap(usage -> createUsage(tenant, usage)
                            .map(Optional::of)
                            .onErrorResume(error -> {
                                log.error("Can not create usage", error);
                                last.set(error);
                                return Mono.just(Optional.empty());
                            }))
                    .filter(Optional::isPresent)
                    .map(Optional::get)
                    .collectList()
                    .flatMap(results -> last.get() != null ? Mono.error(last.get()) : Mono.just(results));
        });
    }

    /** What billing's {@code TenantWebArgumentResolver} did with the {@code X-Tenant} header. */
    private Mono<Tenant> tenant(Tenant tenant) {
        return this.tenants.findTenantById(tenant.getId())
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.TENANT_NOT_FOUND.wrapAsException(tenant.getId())));
    }

    // ── support ─────────────────────────────────────────────────────────────────────────────────

    @Bean
    public graal.systems.support.adapter.PaymentMethodAdapter supportPaymentMethodBridge() {
        return new graal.systems.support.adapter.PaymentMethodAdapter() {
            @Override
            public Mono<Void> createPaymentMethod(Tenant tenant, PaymentMethod paymentMethod) {
                return BillingBridges.this.createPaymentMethod(tenant, paymentMethod);
            }

            @Override
            public Mono<Void> declareSepaMandate(Tenant tenant, PaymentMethod paymentMethod, graal.systems.support.SignatureEvidence evidence) {
                return BillingBridges.this.declareSepaMandate(tenant, paymentMethod, evidence);
            }
        };
    }

    @Bean
    public graal.systems.support.adapter.TenantBillingAdapter supportTenantBillingBridge() {
        return BillingBridges.this::createSubscription;
    }

    // ── system ──────────────────────────────────────────────────────────────────────────────────

    @Bean
    public graal.systems.system.adapter.CostRepositoryAdapter systemCostRepositoryBridge() {
        return BillingBridges.this::findCumulativeCosts;
    }

    @Bean
    public graal.systems.system.adapter.PaymentMethodRepositoryAdapter systemPaymentMethodRepositoryBridge() {
        return BillingBridges.this::findFavoriteOrRandomValidPaymentMethod;
    }

    @Bean
    public graal.systems.system.adapter.UsageRepositoryAdapter systemUsageRepositoryBridge() {
        return new graal.systems.system.adapter.UsageRepositoryAdapter() {
            @Override
            public Mono<Usage> createUsage(Tenant tenant, Usage usage) {
                return BillingBridges.this.createUsage(tenant, usage);
            }

            @Override
            public Mono<List<Usage>> createUsages(Tenant tenant, List<Usage> usages) {
                return BillingBridges.this.createUsages(tenant, usages);
            }
        };
    }
}
