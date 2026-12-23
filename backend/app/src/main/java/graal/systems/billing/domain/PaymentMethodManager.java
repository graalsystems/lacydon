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
            // Trial with no end and no ceiling (2026-11-06, platform administrator): always valid, no amount is
            // lent to it — without this return, the MAX_TRIAL_AMOUNT ceiling would apply to it as to any trial.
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
        // Reading reserved to /tenant/admin (2026-10-05, ReadsRequireAPermissionTest): a member with NO assignment
        // could read the tenant's payment methods.
        return asTenantAdministrator(tenant, listPaymentMethods(tenant).collectList()).flatMapMany(Flux::fromIterable);
    }

    /** No permission check: for internal flows (choosing the payment method of a transaction). */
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
            // The id and the status cannot be patched (review of 2026-11-07): the status is computed (provider,
            // due date, ceiling), and a `replace /id` would write on ANOTHER payment method of the tenant.
            if (!Objects.equals(oldPaymentMethod.getId(), newPaymentMethod.getId())) {
                return Mono.error(StandardErrorCodes.INVALID_PAYMENT_METHOD.wrapAsException("the id of a payment method can not be changed"));
            }
            if (!Objects.equals(oldPaymentMethod.getStatus(), newPaymentMethod.getStatus())) {
                return Mono.error(StandardErrorCodes.INVALID_PAYMENT_METHOD.wrapAsException("the status of a payment method can not be changed"));
            }
            boolean trialBefore = oldPaymentMethod.getDetails() instanceof TrialDetails;
            boolean trialAfter = newPaymentMethod.getDetails() instanceof TrialDetails;
            if ((trialBefore || trialAfter) && !sameDetails(oldPaymentMethod.getDetails(), newPaymentMethod.getDetails())) {
                // A trial neither changes kind nor becomes something else: 400 before any further check.
                if (trialBefore != trialAfter) {
                    return Mono.error(StandardErrorCodes.INVALID_PAYMENT_METHOD.wrapAsException("the type of a payment method can not be changed"));
                }
                return updateTrial(tenant, oldPaymentMethod, newPaymentMethod);
            }
            if (oldPaymentMethod.getFavorite() != newPaymentMethod.getFavorite() && newPaymentMethod.getFavorite()) {

                // Can not set to favorite a non valid payment method: the status IN THE DATABASE, never that of the patch.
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
     * Saves a payment method (ADR 0036). The trial and the bank transfer ({@code in_person}) are carried
     * by the platform; a SEPA direct debit, a card, a PayPal account by the ACTIVE provider
     * ({@link PaymentProviders#active()}), which checks and masks it BEFORE it is written:
     * signed mandate with the manual provider, {@code pm_…} method of the tenant's customer with Stripe.
     * A card or PayPal without Stripe: 400 {@code PAYMENT_PROVIDER_UNSUPPORTED}. A DECLARED SEPA mandate (RUM
     * {@code GRAAL-…}) stays with the manual provider even under Stripe ({@link #providerFor}, 2026-11-06).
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
            // The RUM is drawn for THIS tenant, then signed in the same action: nobody else sees it.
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
                // These payment methods are carried by the platform, without an external provider.
                paymentMethod.setProvider("platform");
                paymentMethod.setRemotePaymentMethodId(null);
            } else {
                // The provider is chosen here, never from the received body.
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
                        // The returned status is computed against the tenant's REAL costs, like any read
                        // (the old `TODO ? check against 0?`, 2026-10-06): against 0, a trial created by a
                        // tenant that had already exceeded its amount came out `succeeded` at creation, then
                        // `failed` at the first re-read.
                        return registered.flatMap(r ->
                                Mono.zip(getTotalCostsForTenant(tenant),
                                                this.localPaymentMethodRepositoryAdapter.createPaymentMethod(tenant, r))
                                        .map(this.updateStatus()));
                    }));
        });
    }

    /**
     * The provider of a NEW payment method: the active one ({@link PaymentProviders#active()}), except for a
     * SEPA direct debit whose reference is a RUM of the manual provider ({@code GRAAL-…}, drawn by
     * {@code POST /stripe/create-setup-intent?provider=manual}) — the declared mandate is signed with it even when
     * Stripe is configured (2026-11-06), as at sign-up. The body is not what chooses: the manual
     * provider only signs a {@code pending} RUM drawn by THIS tenant, otherwise 400 {@code MANDATE_INVALID}.
     */
    private graal.systems.billing.adapter.PaymentProviderAdapter providerFor(PaymentMethod paymentMethod) {
        if (paymentMethod.getDetails() instanceof SepaDetails
                && StringUtils.startsWith(StringUtils.trimToNull(paymentMethod.getRemotePaymentMethodId()), MANUAL_MANDATE_PREFIX)) {
            return this.paymentProviders.manual();
        }
        return this.paymentProviders.active();
    }

    /** The prefix of the manual provider's RUMs ({@code ManualPaymentProviderAdapterImpl.MANDATE_PREFIX}). */
    static final String MANUAL_MANDATE_PREFIX = "GRAAL-";

    /**
     * The bounds of a trial being CREATED (2026-11-06). By default 30 days and €{@value #MAX_TRIAL_AMOUNT}, whatever
     * the body says (as before). The PLATFORM administrator alone sets something else: {@code unlimited: true}
     * (no end and no ceiling: neither {@code expire} nor {@code amount}), or their own due date and ceiling.
     * An {@code unlimited} requested by someone else: 403 {@code UNAUTHORIZED}; a due date or a ceiling requested
     * by someone else is replaced by the defaults, as it always has been.
     */
    private Mono<Boolean> prepareTrial(TrialDetails trial) {
        boolean asked = trial.withoutLimit() || trial.getExpire() != null || trial.getAmount() != null;
        // A HUMAN platform administrator: the bridges' internal call (InternalCall) and the platform's machine
        // tokens get the defaults, and a 403 for `unlimited` (review of 2026-11-07).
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

    /** A trial by the platform administrator: unlimited = no due date or ceiling; otherwise the missing defaults. */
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
     * Changing a trial (unlimited ↔ bounded, due date, ceiling): PLATFORM administrator only, 403
     * {@code UNAUTHORIZED} for anyone else — a tenant administrator does not open themselves an endless trial with a
     * PATCH. Before 2026-11-06, a PATCH of the details was never written (only the metadata was): the
     * response stated a state that the re-read contradicted.
     */
    private Mono<PaymentMethod> updateTrial(Tenant tenant, PaymentMethod oldPaymentMethod, PaymentMethod newPaymentMethod) {
        return this.rbacService.isHumanPlatformAdministrator().flatMap(isPlatformAdministrator -> {
            if (!isPlatformAdministrator) {
                return Mono.<PaymentMethod>error(StandardErrorCodes.UNAUTHORIZED.wrapAsException());
            }
            normalizeTrial((TrialDetails) newPaymentMethod.getDetails());
            // The write targets the old method, whatever the patch carries (review of 2026-11-07).
            newPaymentMethod.setId(oldPaymentMethod.getId());
            newPaymentMethod.setUpdated(this.instantFactory.now());
            return Mono.zip(getTotalCostsForTenant(tenant),
                            this.localPaymentMethodRepositoryAdapter.updatePaymentMethodDetails(tenant, newPaymentMethod))
                    .map(updateStatus());
        });
    }

    /**
     * Same details? For a trial, field by field, the amount by currency and VALUE ({@code 200} = {@code 200.00}:
     * an amount re-read through a JSON Patch does not always have the scale or the class of the original).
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
                        // The favorite cannot be deleted — except the favorite TRIAL, which the platform administrator
                        // removes (2026-11-06): the favorite then moves to another valid method, if one remains.
                        Mono<Boolean> allowed = !favorite
                                ? Mono.just(true)
                                : paymentMethod.getDetails() instanceof TrialDetails
                                ? this.rbacService.isHumanPlatformAdministrator()
                                : Mono.just(false);
                        return allowed.flatMap(ok -> {
                            if (!ok) {
                                return Mono.<PaymentMethod>error(StandardErrorCodes.CAN_NOT_DELETE_FAVORITE.wrapAsException());
                            }
                            // The provider that carries it detaches it (mandate revoked, Stripe method detached from the
                            // customer); its failure does not hold back the local deletion.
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

    /** The favorite goes to a remaining VALID method (the first created), if there is one; otherwise no favorite. */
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
     * Sweep of the writes (2026-10-03): NO permission check — any user of the tenant, even
     * without an assignment, added, changed and deleted the tenant's payment methods. Now {@code /tenant/admin} on
     * the
     * tenant (the Tenant Administrator).
     */
    private <T> Mono<T> asTenantAdministrator(Tenant tenant, Mono<T> work) {
        return this.rbacService.doIfPermission(tenant, graal.systems.security.rbac.CommonActions.TENANT, tenant.getId(),
                graal.systems.security.rbac.CommonActions.TENANT_ADMIN, work);
    }
}
