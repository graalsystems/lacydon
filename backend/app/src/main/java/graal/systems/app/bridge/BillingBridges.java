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
 * Les ponts vers le domaine <strong>billing</strong> : ce que le support cree a l'inscription d'un
 * locataire, et ce que {@code system} consomme pendant les runs (usages, moyen de paiement).
 *
 * <h2>Ce qui est remplace</h2>
 * <p>{@code support/extensions/remote-billing} et {@code system/extensions/remote-billing} :
 * 5 adaptateurs, 7 methodes, vers {@code /api/v1/paymentmethods}, {@code /subscriptions},
 * {@code /costs} et {@code /usages} du meme processus. {@code createUsage} est appele a CHAQUE
 * evenement {@code complete} d'un run : c'etait un auto-appel HTTP par run termine.</p>
 *
 * <h2>Meme semantique que l'appel HTTP</h2>
 * <ul>
 *   <li><strong>Identite</strong> : {@code SubscriptionManager.createSubscription} n'accepte que
 *       l'emetteur plateforme ; l'inscription publique ({@code POST /tickets}, sans utilisateur)
 *       n'aboutissait que grace au jeton interne. {@link InternalCall} le reproduit ;</li>
 *   <li><strong>Locataire</strong> : relu par le {@link TenantManagerInputPort} de billing,
 *       {@code TENANT_NOT_FOUND} s'il manque ;</li>
 *   <li><strong>Absence</strong> : {@code GET /paymentmethods?favorite|random} sans resultat
 *       repondait 200 sans corps, que l'adaptateur rendait en {@code Mono} vide : le pont aussi.
 *       Une erreur du gestionnaire ({@code PAYMENT_VALID_METHOD_NOT_FOUND}) remonte telle quelle ;</li>
 *   <li><strong>Lot d'usages</strong> : un par un, dans l'ordre ; un echec n'arrete pas les
 *       suivants, et la derniere erreur est levee a la fin — la boucle de l'adaptateur Feign ;</li>
 *   <li><strong>Copies</strong> : billing ecrit dans le moyen de paiement et l'usage qu'il recoit ;
 *       l'appelant garde les siens intacts ({@link BridgeCopies}).</li>
 * </ul>
 *
 * <h2>Ecarts assumes, tous dans le sens de l'exactitude</h2>
 * <ul>
 *   <li>Societe et contact d'un abonnement : le modele d'echange genere perdait {@code website},
 *       {@code countryCode} et {@code vatId} (il ecrivait {@code vat}), et typait {@code city} en
 *       nombre — la conversion MapStruct {@code new BigDecimal(city)} levait donc
 *       {@code NumberFormatException} sur toute ville ecrite en lettres, et l'inscription d'une
 *       entreprise echouait. Le pont transmet les objets du domaine, champs compris.</li>
 *   <li>{@code findCumulativeCosts} : {@code CostStatsMixin} deroule le montant
 *       ({@code @JsonUnwrapped} : {@code amount}, {@code currency}) alors que le modele d'echange
 *       attendait une cle {@code total} : l'adaptateur rendait TOUJOURS un {@code Mono} vide. Le
 *       pont rend le total. Le port n'a aucun appelant ({@code JobManager} l'injecte sans
 *       l'utiliser).</li>
 *   <li>{@code deletePaymentMethod} : l'adaptateur rendait {@code null} — un
 *       {@code NullPointerException} des l'abonnement — sans aucun appel HTTP derriere, et sans
 *       appelant ; le pont a repondu {@code feature_disabled} jusqu'au 2026-10-19. La methode est
 *       RETIREE du port {@code TenantBillingAdapter} : elle ne disait pas quel moyen de paiement
 *       supprimer, n'avait aucun appelant, et la suppression est servie par
 *       {@code DELETE /paymentmethods/{id}} ({@code PaymentMethodManager.deletePaymentMethodById},
 *       {@code /tenant/admin}, mandat SEPA revoque, favori protege).</li>
 *   <li>{@code declareSepaMandate} (2026-10-19) : un prelevement SEPA declare sur le formulaire
 *       d'abonnement est signe par le fournisseur MANUEL a la creation du locataire.</li>
 *   <li>L'usage rendu par {@code createUsage} porte son {@code id} ; le modele d'echange n'en avait
 *       pas.</li>
 * </ul>
 */
@Slf4j
@Configuration(proxyBeanMethods = false)
public class BillingBridges {

    /** Fenetre de {@code findCumulativeCosts}, reprise de l'adaptateur Feign ({@code // TODO} compris). */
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

    // ── Les operations, une par route REST jadis appelee ────────────────────────────────────────

    /**
     * {@code POST /paymentmethods}. Le convertisseur de l'adaptateur Feign refusait en
     * {@code UNKNOWN} des details qui ne sont pas l'un des cinq types connus : refus conserve.
     */
    Mono<Void> createPaymentMethod(Tenant tenant, PaymentMethod paymentMethod) {
        return this.internalCall.as(tenant.getId(), Mono.defer(() -> {
            if (paymentMethod == null) {
                // Corps vide : le handler ne recevait rien a creer, et repondait sans rien faire.
                return Mono.empty();
            }
            if (!isKnown(paymentMethod.getDetails())) {
                return Mono.error(StandardErrorCodes.UNKNOWN.wrapAsException());
            }
            PaymentMethod copy = BridgeCopies.copy(paymentMethod);
            // L'inscription est PUBLIQUE et ce pont agit sous l'identité interne, que billing tient pour
            // l'administrateur de la plateforme : un essai venu d'elle ne choisit ni « sans limite », ni son
            // échéance, ni son plafond (2026-11-06) — billing lui pose les défauts (30 jours, 200 €).
            if (copy.getDetails() instanceof TrialDetails trial) {
                trial.setUnlimited(null);
                trial.setExpire(null);
                trial.setAmount(null);
            }
            return tenant(tenant).flatMap(t -> this.paymentMethods.createPaymentMethod(t, copy));
        }).then());
    }

    /**
     * Un prélèvement SEPA déclaré à l'inscription (2026-10-19) : le fournisseur manuel tire la RUM du
     * locataire et la signe ({@code PaymentMethodManager.createPaymentMethodUnderNewMandate}), sous
     * l'identité interne comme {@link #createPaymentMethod}. L'IBAN reçu est en clair : il est scellé
     * par billing sous le coffre du locataire, jamais journalisé ici.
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

    /** {@code POST /subscriptions} : un abonnement neuf, societe et contact de l'inscription. */
    Mono<Void> createSubscription(Tenant tenant, SubscriptionDetails details) {
        return this.internalCall.as(tenant.getId(), tenant(tenant)
                .flatMap(t -> {
                    Subscription subscription = new Subscription();
                    subscription.setCompany(BridgeCopies.copy(details.getCompany()));
                    subscription.setContact(BridgeCopies.copy(details.getContact()));
                    log.info("Create subscription {}", subscription);
                    return this.subscriptions.createSubscription(t, subscription);
                })
                .then());
    }

    /** {@code GET /paymentmethods?favorite|random}. */
    Mono<PaymentMethod> findFavoriteOrRandomValidPaymentMethod(Tenant tenant) {
        return this.internalCall.as(tenant.getId(), tenant(tenant)
                .flatMap(this.paymentMethods::findFavoriteOrRandomValidPaymentMethod));
    }

    /** {@code GET /costs?for=tenant} sur dix ans. */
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
                // recordUsage, pas createUsage : l'usage d'une période garde sa date de fin (2026-10-26) — la
                // clôture du mois, écrite le 1er à 0 h 05, appartient au mois qui s'achève.
                .flatMap(t -> this.usages.recordUsage(t, BridgeCopies.copy(usage))));
    }

    /** {@code POST /usages} en boucle, comme l'adaptateur Feign : voir la javadoc de la classe. */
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

    /** Ce que {@code TenantWebArgumentResolver} de billing faisait de l'en-tete {@code X-Tenant}. */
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
