package graal.systems.billing.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.billing.Constants;
import graal.systems.billing.MandateEvidence;
import graal.systems.billing.StandardErrorCodes;
import graal.systems.billing.adapter.LocalPaymentMethodRepositoryAdapter;
import graal.systems.billing.port.CostManagerInputPort;
import graal.systems.billing.port.PaymentMethodManagerInputPort;
import graal.systems.core.*;
import graal.systems.core.date.InstantFactory;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.function.Tuple2;

import javax.money.Monetary;
import javax.money.MonetaryAmount;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.function.Function;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class PaymentMethodManager implements PaymentMethodManagerInputPort {

    public static final int MAX_TRIAL_AMOUNT = 200;

    private final LocalPaymentMethodRepositoryAdapter localPaymentMethodRepositoryAdapter;
    private final PaymentProviders paymentProviders;
    private final CostManagerInputPort costManagerInputPort;
    @Getter
    private final InstantFactory instantFactory;
    private final graal.systems.security.rbac.RbacService rbacService;

    private Function<Tuple2<MonetaryAmount, List<PaymentMethod>>, List<PaymentMethod>> updateStatusForList() {
        return t2 -> {
            MonetaryAmount total = t2.getT1();
            List<PaymentMethod> pms = t2.getT2();
            pms.forEach(pm -> {
                updateStatus(pm, total);
            });
            return pms;
        };
    }

    private Function<Tuple2<MonetaryAmount, PaymentMethod>, PaymentMethod> updateStatus() {
        return t2 -> {
            MonetaryAmount total = t2.getT1();
            PaymentMethod pm = t2.getT2();
            updateStatus(pm, total);
            return pm;
        };
    }

    private void updateStatus(PaymentMethod pm, MonetaryAmount total) {
        log.debug("Updating status of payment method {} knowing amount {}", pm, total);
        if (pm.getDetails() instanceof TrialDetails trial) {
            // Essai sans fin ni plafond (2026-11-06, administrateur de la plateforme) : toujours valide, aucun montant
            // ne lui est prêté — sans ce retour, le plafond de MAX_TRIAL_AMOUNT lui serait appliqué comme à tout essai.
            if (trial.withoutLimit()) {
                pm.setStatus(Constants.SUCCEEDED);
                return;
            }
            if (trial.getAmount() == null) {
                MonetaryAmount amount = Monetary.getDefaultAmountFactory()
                        .setCurrency(Constants.DEFAULT_CURRENCY)
                        .setNumber(MAX_TRIAL_AMOUNT)
                        .setContext(Constants.DEFAULT_MONETARY_CONTEXT)
                        .create();
                trial.setAmount(amount);
            }
            if (total.getNumber().intValue() > trial.getAmount().getNumber().intValue()) {
                log.info("Actual total {} greater than {} for payment method {}, status failed", pm, total.getNumber().intValue(), trial.getAmount().getNumber().intValue());
                pm.setStatus(Constants.FAILED);
                return;
            }

            if (trial.getExpire() != null && this.instantFactory.now().isAfter(trial.getExpire())) {
                log.info("Trial expired for payment method {}, status failed", pm);
                pm.setStatus(Constants.FAILED);
                return;
            }
            pm.setStatus(Constants.SUCCEEDED);
        } else if (pm.getDetails() instanceof InPersonDetails) {
            pm.setStatus(Constants.SUCCEEDED);
        }
        log.debug("Status of payment method {} updated, knowing amount {}", pm, total);
    }

    @Override
    public Flux<PaymentMethod> findPaymentMethods(Tenant tenant) {
        // Lecture réservée à /tenant/admin (2026-10-05, ReadsRequireAPermissionTest) : un membre SANS affectation
        // lisait les moyens de paiement du locataire.
        return asTenantAdministrator(tenant, listPaymentMethods(tenant).collectList()).flatMapMany(Flux::fromIterable);
    }

    /** Sans contrôle de droit : pour les flux internes (choix du moyen de paiement d'une transaction). */
    private Flux<PaymentMethod> listPaymentMethods(Tenant tenant) {
        return Mono.zip(
                        getTotalCostsForTenant(tenant),
                        this.localPaymentMethodRepositoryAdapter.findPaymentMethods(tenant)
                                .collectList()
                )
                .map(updateStatusForList())
                .flatMapMany(e -> Flux.fromIterable(e));
    }

    @Override
    public Mono<PaymentMethod> findPaymentMethodById(Tenant tenant, String id) {
        return asTenantAdministrator(tenant, Mono.defer(() -> Mono.zip(
                        getTotalCostsForTenant(tenant),
                        this.localPaymentMethodRepositoryAdapter.findPaymentMethodById(tenant, id)
                )
                .map(updateStatus())));
    }

    @Override
    public Mono<PaymentMethod> findFavoriteOrRandomValidPaymentMethod(Tenant tenant) {
        return
                listPaymentMethods(tenant)
                        .collectList()
                        .map(pms -> {

                            log.debug("Found payment methods {} for tenant {}/{}", pms, tenant.getName(), tenant.getId());

                            // A trial is present and valid, and is in favorite, returns now
                            Optional<PaymentMethod> trial = pms.stream().filter(pm ->
                                            pm.getDetails() instanceof TrialDetails &&
                                                    pm.getFavorite() &&
                                                    Constants.SUCCEEDED.equals(pm.getStatus()))
                                    .findFirst();
                            if (trial.isPresent()) {
                                return trial.get();
                            }

                            log.debug("No trial found for tenant, looking for favorite payment method for tenant {}/{}", tenant.getName(), tenant.getId());

                            // A payment method is favorite and valid, returns now
                            Optional<PaymentMethod> favorite = pms
                                    .stream()
                                    .filter(pm ->
                                            pm.getFavorite() != null &&
                                                    pm.getFavorite() &&
                                                    Constants.SUCCEEDED.equals(pm.getStatus())
                                    ).findFirst();

                            // Else random
                            return favorite.orElseGet(() -> {
                                log.debug("No favorite payment method found, looking for random for tenant {}/{}", tenant.getName(), tenant.getId());

                                Random rand = new Random();
                                List<PaymentMethod> activePaymentMethods = pms
                                        .stream()
                                        .filter(pm ->
                                                Constants.SUCCEEDED.equals(pm.getStatus())
                                        )
                                        .toList();
                                if (activePaymentMethods.size() == 0) {
                                    throw StandardErrorCodes.PAYMENT_VALID_METHOD_NOT_FOUND.wrapAsException();
                                }
                                return activePaymentMethods.get(rand.nextInt(activePaymentMethods.size()));
                            });
                        });
    }

    private Mono<MonetaryAmount> getTotalCostsForTenant(Tenant tenant) {
        Instant now = this.instantFactory.now();
        return this.costManagerInputPort.getCostsForTenant(tenant,
                        now.atOffset(ZoneOffset.UTC).minusDays(3650).toInstant(), // TODO
                        now.atOffset(ZoneOffset.UTC).toInstant())
                .map(CostStats::getTotal);
    }

    @Override
    public Mono<PaymentMethod> updatePaymentMethod(Tenant tenant, PaymentMethod oldPaymentMethod, PaymentMethod newPaymentMethod) {
        return asTenantAdministrator(tenant, Mono.defer(() -> {
            // L'identifiant et le statut ne se patchent pas (revue du 2026-11-07) : le statut se calcule (fournisseur,
            // échéance, plafond), et un `replace /id` écrirait sur un AUTRE moyen de paiement du locataire.
            if (!Objects.equals(oldPaymentMethod.getId(), newPaymentMethod.getId())) {
                return Mono.error(StandardErrorCodes.INVALID_PAYMENT_METHOD.wrapAsException("the id of a payment method can not be changed"));
            }
            if (!Objects.equals(oldPaymentMethod.getStatus(), newPaymentMethod.getStatus())) {
                return Mono.error(StandardErrorCodes.INVALID_PAYMENT_METHOD.wrapAsException("the status of a payment method can not be changed"));
            }
            boolean trialBefore = oldPaymentMethod.getDetails() instanceof TrialDetails;
            boolean trialAfter = newPaymentMethod.getDetails() instanceof TrialDetails;
            if ((trialBefore || trialAfter) && !sameDetails(oldPaymentMethod.getDetails(), newPaymentMethod.getDetails())) {
                // Un essai ne change ni de sorte, ni ne devient autre chose : 400 avant tout contrôle de plus.
                if (trialBefore != trialAfter) {
                    return Mono.error(StandardErrorCodes.INVALID_PAYMENT_METHOD.wrapAsException("the type of a payment method can not be changed"));
                }
                return updateTrial(tenant, oldPaymentMethod, newPaymentMethod);
            }
            if (oldPaymentMethod.getFavorite() != newPaymentMethod.getFavorite() && newPaymentMethod.getFavorite()) {

                // Can not set to favorite a non valid payment method : le statut EN BASE, jamais celui du patch.
                if (!Constants.SUCCEEDED.equals(oldPaymentMethod.getStatus())) {
                    throw StandardErrorCodes.CAN_NOT_SET_FAVORITE.wrapAsException();
                }

                // Change favorite
                return this.localPaymentMethodRepositoryAdapter.updateFavoritePaymentMethod(tenant, newPaymentMethod).thenReturn(newPaymentMethod);
            }
            return Mono.zip(
                            getTotalCostsForTenant(tenant),
                            this.localPaymentMethodRepositoryAdapter.updatePaymentMethod(tenant, newPaymentMethod)
                    )
                    .map(updateStatus());
        }));
    }

    /**
     * Enregistre un moyen de paiement (ADR 0036). L'essai et le virement ({@code in_person}) sont portés
     * par la plateforme ; un prélèvement SEPA, une carte, un compte PayPal par le fournisseur ACTIF
     * ({@link PaymentProviders#active()}), qui le vérifie et le masque AVANT qu'il soit écrit :
     * mandat signé chez le fournisseur manuel, moyen {@code pm_…} du client du locataire chez Stripe.
     * Une carte ou PayPal sans Stripe : 400 {@code PAYMENT_PROVIDER_UNSUPPORTED}. Un mandat SEPA DÉCLARÉ (RUM
     * {@code GRAAL-…}) reste chez le fournisseur manuel même sous Stripe ({@link #providerFor}, 2026-11-06).
     */
    @Override
    public Mono<PaymentMethod> createPaymentMethod(Tenant tenant, PaymentMethod paymentMethod, MandateEvidence evidence) {
        return asTenantAdministrator(tenant, Mono.defer(() -> create(tenant, paymentMethod, evidence, () -> providerFor(paymentMethod))));
    }

    @Override
    public Mono<PaymentMethod> createPaymentMethodUnderNewMandate(Tenant tenant, PaymentMethod paymentMethod, MandateEvidence evidence) {
        return asTenantAdministrator(tenant, Mono.defer(() -> {
            if (paymentMethod == null || !(paymentMethod.getDetails() instanceof SepaDetails)) {
                return Mono.error(StandardErrorCodes.INVALID_PAYMENT_METHOD.wrapAsException("not a SEPA direct debit"));
            }
            graal.systems.billing.adapter.PaymentProviderAdapter manual = this.paymentProviders.manual();
            // La RUM est tirée pour CE locataire, puis signée dans le même geste : personne d'autre ne la voit.
            return manual.createSetup(tenant, null).flatMap(setup -> {
                paymentMethod.setRemotePaymentMethodId(setup.getMandateReference());
                return create(tenant, paymentMethod, evidence, () -> manual);
            });
        }));
    }

    private Mono<PaymentMethod> create(Tenant tenant, PaymentMethod paymentMethod, MandateEvidence evidence,
                                       java.util.function.Supplier<graal.systems.billing.adapter.PaymentProviderAdapter> provider) {
        return Mono.defer(() -> {
            log.info("Create payment method for tenant {}: {}", tenant.getId(),
                    paymentMethod.getDetails() == null ? null : paymentMethod.getDetails().getClass().getSimpleName());
            if (paymentMethod.getDetails() == null) {
                return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("details"));
            }
            boolean platform = paymentMethod.getDetails() instanceof TrialDetails
                    || paymentMethod.getDetails() instanceof InPersonDetails;
            if (platform) {
                // Ces moyens de paiement sont portés par la plateforme, sans fournisseur externe.
                paymentMethod.setProvider("platform");
                paymentMethod.setRemotePaymentMethodId(null);
            } else {
                // Le fournisseur se choisit ici, jamais par le corps reçu.
                paymentMethod.setProvider(null);
                paymentMethod.setStatus(null);
            }
            Mono<Boolean> ready = paymentMethod.getDetails() instanceof TrialDetails trial
                    ? prepareTrial(trial)
                    : Mono.just(true);
            return ready.then(this.localPaymentMethodRepositoryAdapter.findPaymentMethods(tenant)
                    .collectList()
                    .flatMap(pms -> {
                        paymentMethod.setId(UUID.randomUUID().toString());
                        paymentMethod.setUpdated(this.instantFactory.now());
                        paymentMethod.setCreated(this.instantFactory.now());
                        // Set favorite if unique
                        paymentMethod.setFavorite(pms.size() == 0);
                        Mono<PaymentMethod> registered = platform
                                ? Mono.just(paymentMethod)
                                : provider.get().register(tenant, paymentMethod, evidence);
                        // Le statut rendu se calcule contre les coûts RÉELS du locataire, comme toute lecture
                        // (l'ancien `TODO ? check against 0?`, 2026-10-06) : contre 0, un essai créé par un
                        // locataire qui a déjà dépassé son montant sortait `succeeded` à la création, puis
                        // `failed` à la première relecture.
                        return registered.flatMap(r ->
                                Mono.zip(getTotalCostsForTenant(tenant),
                                                this.localPaymentMethodRepositoryAdapter.createPaymentMethod(tenant, r))
                                        .map(this.updateStatus()));
                    }));
        });
    }

    /**
     * Le fournisseur d'un NOUVEAU moyen de paiement : l'actif ({@link PaymentProviders#active()}), sauf pour un
     * prélèvement SEPA dont la référence est une RUM du fournisseur manuel ({@code GRAAL-…}, tirée par
     * {@code POST /stripe/create-setup-intent?provider=manual}) — le mandat déclaré se signe chez lui même quand
     * Stripe est configuré (2026-11-06), comme à l'inscription. Ce n'est pas le corps qui choisit : le fournisseur
     * manuel ne signe qu'une RUM {@code pending} tirée par CE locataire, sinon 400 {@code MANDATE_INVALID}.
     */
    private graal.systems.billing.adapter.PaymentProviderAdapter providerFor(PaymentMethod paymentMethod) {
        if (paymentMethod.getDetails() instanceof SepaDetails
                && StringUtils.startsWith(StringUtils.trimToNull(paymentMethod.getRemotePaymentMethodId()), MANUAL_MANDATE_PREFIX)) {
            return this.paymentProviders.manual();
        }
        return this.paymentProviders.active();
    }

    /** Le préfixe des RUM du fournisseur manuel ({@code ManualPaymentProviderAdapterImpl.MANDATE_PREFIX}). */
    static final String MANUAL_MANDATE_PREFIX = "GRAAL-";

    /**
     * Les bornes d'un essai qu'on CRÉE (2026-11-06). Par défaut 30 jours et {@value #MAX_TRIAL_AMOUNT} €, quoi que
     * dise le corps (comme avant). L'administrateur de la PLATEFORME seul pose autre chose : {@code unlimited: true}
     * (sans fin ni plafond : ni {@code expire} ni {@code amount}), ou sa propre échéance et son propre plafond.
     * Un {@code unlimited} demandé par un autre : 403 {@code UNAUTHORIZED} ; une échéance ou un plafond demandés
     * par un autre sont remplacés par les défauts, comme ils l'ont toujours été.
     */
    private Mono<Boolean> prepareTrial(TrialDetails trial) {
        boolean asked = trial.withoutLimit() || trial.getExpire() != null || trial.getAmount() != null;
        // Un administrateur HUMAIN de la plateforme : l'appel interne des ponts (InternalCall) et les jetons machine
        // de la plateforme reçoivent les défauts, et un 403 pour `unlimited` (revue du 2026-11-07).
        Mono<Boolean> platform = asked ? this.rbacService.isHumanPlatformAdministrator() : Mono.just(false);
        return platform.map(isPlatformAdministrator -> {
            if (trial.withoutLimit() && !isPlatformAdministrator) {
                throw StandardErrorCodes.UNAUTHORIZED.wrapAsException();
            }
            if (isPlatformAdministrator) {
                normalizeTrial(trial);
            } else {
                trial.setUnlimited(null);
                trial.setExpire(this.instantFactory.now().plus(30, ChronoUnit.DAYS));
                trial.setAmount(defaultTrialAmount());
            }
            return true;
        });
    }

    /** Un essai de l'administrateur de la plateforme : sans limite = ni échéance ni plafond ; sinon les défauts manquants. */
    private void normalizeTrial(TrialDetails trial) {
        if (trial.withoutLimit()) {
            trial.setUnlimited(true);
            trial.setExpire(null);
            trial.setAmount(null);
            return;
        }
        trial.setUnlimited(null);
        if (trial.getExpire() == null) {
            trial.setExpire(this.instantFactory.now().plus(30, ChronoUnit.DAYS));
        }
        if (trial.getAmount() == null) {
            trial.setAmount(defaultTrialAmount());
        } else if (trial.getAmount().isNegative()) {
            throw StandardErrorCodes.INVALID_PAYMENT_METHOD.wrapAsException("the amount of a trial can not be negative");
        }
    }

    private static MonetaryAmount defaultTrialAmount() {
        return Monetary.getDefaultAmountFactory()
                .setCurrency(Constants.DEFAULT_CURRENCY)
                .setNumber(MAX_TRIAL_AMOUNT)
                .setContext(Constants.DEFAULT_MONETARY_CONTEXT)
                .create();
    }

    /**
     * Modifier un essai (sans limite ↔ borné, échéance, plafond) : administrateur de la PLATEFORME seul, 403
     * {@code UNAUTHORIZED} pour tout autre — un administrateur de locataire ne s'ouvre pas un essai sans fin par un
     * PATCH. Avant le 2026-11-06, un PATCH des détails n'était jamais écrit (seules les métadonnées l'étaient) : la
     * réponse disait un état que la relecture démentait.
     */
    private Mono<PaymentMethod> updateTrial(Tenant tenant, PaymentMethod oldPaymentMethod, PaymentMethod newPaymentMethod) {
        return this.rbacService.isHumanPlatformAdministrator().flatMap(isPlatformAdministrator -> {
            if (!isPlatformAdministrator) {
                return Mono.<PaymentMethod>error(StandardErrorCodes.UNAUTHORIZED.wrapAsException());
            }
            normalizeTrial((TrialDetails) newPaymentMethod.getDetails());
            // L'écriture vise l'ancien moyen, quoi que porte le patch (revue du 2026-11-07).
            newPaymentMethod.setId(oldPaymentMethod.getId());
            newPaymentMethod.setUpdated(this.instantFactory.now());
            return Mono.zip(getTotalCostsForTenant(tenant),
                            this.localPaymentMethodRepositoryAdapter.updatePaymentMethodDetails(tenant, newPaymentMethod))
                    .map(updateStatus());
        });
    }

    /**
     * Mêmes détails ? Pour un essai, champ par champ, le montant par devise et VALEUR ({@code 200} = {@code 200.00} :
     * un montant relu par un JSON Patch n'a pas toujours l'échelle ni la classe de l'original).
     */
    static boolean sameDetails(Details before, Details after) {
        if (before instanceof TrialDetails a && after instanceof TrialDetails b) {
            return a.withoutLimit() == b.withoutLimit()
                    && Objects.equals(a.getExpire(), b.getExpire())
                    && sameAmount(a.getAmount(), b.getAmount());
        }
        return Objects.equals(before, after);
    }

    private static boolean sameAmount(MonetaryAmount a, MonetaryAmount b) {
        if (a == null || b == null) {
            return a == b;
        }
        return Objects.equals(a.getCurrency(), b.getCurrency())
                && a.getNumber().numberValue(java.math.BigDecimal.class).compareTo(b.getNumber().numberValue(java.math.BigDecimal.class)) == 0;
    }

    @Override
    public Mono<PaymentMethod> deletePaymentMethodById(Tenant tenant, String id) {
        return asTenantAdministrator(tenant, Mono.defer(() -> {
            return this.localPaymentMethodRepositoryAdapter.findPaymentMethodById(tenant, id)
                    .flatMap(paymentMethod -> {
                        boolean favorite = paymentMethod.getFavorite() != null && paymentMethod.getFavorite();
                        // Le favori ne se supprime pas — sauf l'ESSAI favori, que l'administrateur de la plateforme
                        // retire (2026-11-06) : le favori passe alors à un autre moyen valide, s'il en reste un.
                        Mono<Boolean> allowed = !favorite
                                ? Mono.just(true)
                                : paymentMethod.getDetails() instanceof TrialDetails
                                ? this.rbacService.isHumanPlatformAdministrator()
                                : Mono.just(false);
                        return allowed.flatMap(ok -> {
                            if (!ok) {
                                return Mono.<PaymentMethod>error(StandardErrorCodes.CAN_NOT_DELETE_FAVORITE.wrapAsException());
                            }
                            // Le fournisseur qui le porte le détache (mandat révoqué, moyen Stripe détaché du
                            // client) ; son échec ne retient pas la suppression locale.
                            return Mono.defer(() -> this.paymentProviders.of(paymentMethod).detach(tenant, paymentMethod))
                                    .onErrorResume(e -> {
                                        log.warn("Can not detach payment method {}/{} for tenant {}/{}", paymentMethod.getId(), paymentMethod.getRemotePaymentMethodId(), tenant.getName(), tenant.getId(), e);
                                        return Mono.empty();
                                    })
                                    .then(this.localPaymentMethodRepositoryAdapter.deletePaymentMethod(tenant, paymentMethod))
                                    .then(Mono.defer(() -> favorite ? passFavorite(tenant) : Mono.<Void>empty()))
                                    .thenReturn(paymentMethod);
                        });
                    });
        }));
    }

    /** Le favori à un moyen VALIDE restant (le premier créé), s'il y en a un ; sinon aucun favori. */
    private Mono<Void> passFavorite(Tenant tenant) {
        return listPaymentMethods(tenant)
                .filter(pm -> Constants.SUCCEEDED.equals(pm.getStatus()))
                .sort(Comparator.comparing(PaymentMethod::getCreated, Comparator.nullsLast(Comparator.naturalOrder())))
                .next()
                .flatMap(next -> this.localPaymentMethodRepositoryAdapter.updateFavoritePaymentMethod(tenant, next));
    }

    @Override
    public Mono<Void> updatePaymentMethodStatusByRemotePaymentMethodId(Tenant tenant, String remotePaymentMethodId, String status) {
        return this.localPaymentMethodRepositoryAdapter.findPaymentMethodByRemotePaymentMethodId(tenant, remotePaymentMethodId)
                .flatMap(paymentMethod ->
                        this.localPaymentMethodRepositoryAdapter
                                .findPaymentMethods(tenant)
                                .collectList()
                                .flatMap(pms ->
                                        this.localPaymentMethodRepositoryAdapter
                                                .updatePaymentMethodStatusByRemotePaymentMethodId(tenant, remotePaymentMethodId, status, pms.size() == 0, this.instantFactory.now())));
    }

    @Override
    public Mono<Void> updatePaymentMethodMandateByRemotePaymentMethodId(Tenant tenant, String remotePaymentMethodId, Map<String, Object> mandate) {
        return this.localPaymentMethodRepositoryAdapter
                .updatePaymentMethodMandateByRemotePaymentMethodId(tenant, remotePaymentMethodId, mandate, this.instantFactory.now());
    }

    /**
     * Balayage des écritures (2026-10-03) : AUCUN contrôle de droit — tout utilisateur du locataire, même
     * sans affectation, ajoutait, modifiait et supprimait les moyens de paiement du locataire. Désormais {@code /tenant/admin} sur le locataire (le Tenant Administrator).
     */
    private <T> Mono<T> asTenantAdministrator(Tenant tenant, Mono<T> work) {
        return this.rbacService.doIfPermission(tenant, graal.systems.security.rbac.CommonActions.TENANT, tenant.getId(),
                graal.systems.security.rbac.CommonActions.TENANT_ADMIN, work);
    }
}
