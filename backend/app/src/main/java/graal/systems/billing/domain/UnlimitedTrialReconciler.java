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

import graal.systems.billing.BillingMode;
import graal.systems.billing.adapter.LocalPaymentMethodRepositoryAdapter;
import graal.systems.billing.adapter.TenantRegistryAdapter;
import graal.systems.billing.Constants;
import graal.systems.core.PaymentMethod;
import graal.systems.core.SystemAuthentications;
import graal.systems.core.Tenant;
import graal.systems.core.TrialDetails;
import graal.systems.core.date.InstantFactory;
import graal.systems.jdbc.cluster.LeaderElection;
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
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Les locataires de la liste {@code graal.billing.unlimited-trial-tenants} ont TOUJOURS un essai sans fin ni plafond
 * (2026-11-08 : par exemple le locataire de l'exploitant lui-même, sans date de fin). #660 réserve l'essai sans fin
 * à un administrateur HUMAIN de la plateforme, par l'API : aucun jeton machine ne peut le poser. Ici, la décision est dans la configuration du déploiement (values du chart, revue et fusionnée par
 * un humain), pas dans un appel : le jeton {@code graal-seed} n'y gagne rien.
 *
 * <p>Mode {@code saas} seulement (en {@code self-hosted}, les moyens de paiement répondent 501). La réplique leader
 * passe au démarrage puis toutes les {@code interval} : un locataire de la liste créé plus tard reçoit son essai au
 * passage suivant. Idempotent : un essai sans fin déjà présent n'est pas touché, ni son statut de favori (le
 * locataire peut en préférer un autre). Créé, il devient le favori, comme le veut la demande. Retirer le locataire de
 * la liste ne retire pas l'essai : c'est un geste de l'administrateur de la plateforme dans la console.</p>
 */
@Slf4j
@Service
public class UnlimitedTrialReconciler implements SmartLifecycle {

    static final String CREATED = "créé";

    private final LocalPaymentMethodRepositoryAdapter paymentMethods;
    private final TenantRegistryAdapter tenants;
    private final BillingMode mode;
    private final LeaderElection leadership;
    private final InstantFactory instantFactory;
    private final Set<String> tenantIds;
    private final Duration interval;
    private final String issuers;
    private volatile Disposable loop;

    @Autowired
    public UnlimitedTrialReconciler(LocalPaymentMethodRepositoryAdapter paymentMethods, TenantRegistryAdapter tenants,
                                    BillingMode mode, ObjectProvider<LeaderElection> leadership, InstantFactory instantFactory,
                                    @Value("${graal.billing.unlimited-trial-tenants:}") String tenantIds,
                                    @Value("${graal.billing.unlimited-trial-interval:PT10M}") Duration interval,
                                    @Value("${keycloak.issuers:}") String issuers) {
        this(paymentMethods, tenants, mode, leadership.getIfAvailable(() -> LeaderElection.ALWAYS), instantFactory,
                parse(tenantIds), interval, issuers);
    }

    UnlimitedTrialReconciler(LocalPaymentMethodRepositoryAdapter paymentMethods, TenantRegistryAdapter tenants,
                             BillingMode mode, LeaderElection leadership, InstantFactory instantFactory,
                             Set<String> tenantIds, Duration interval, String issuers) {
        this.paymentMethods = paymentMethods;
        this.tenants = tenants;
        this.mode = mode;
        this.leadership = leadership;
        this.instantFactory = instantFactory;
        this.tenantIds = tenantIds;
        this.interval = interval;
        this.issuers = issuers;
    }

    /** {@code "operateur, acme"} → {@code [operateur, acme]} ; vide → aucun. */
    static Set<String> parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return Set.of();
        }
        return Arrays.stream(raw.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    boolean active() {
        return this.mode.isSaas() && !this.tenantIds.isEmpty()
                && this.interval != null && !this.interval.isZero() && !this.interval.isNegative();
    }

    /** Un passage. Rend les locataires où un essai a été créé. Un locataire absent ou en échec n'arrête pas les autres. */
    Mono<List<String>> reconcile() {
        if (!active() || !this.leadership.isLeader()) {
            return Mono.just(List.of());
        }
        return Flux.fromIterable(this.tenantIds)
                .concatMap(id -> this.tenants.findTenantById(id)
                        .flatMap(tenant -> SystemAuthentications.runAsSystem(ensure(tenant), tenant.getId(), this.issuers))
                        .onErrorResume(e -> {
                            log.error("essai sans fin de {} : échec, reprise au prochain passage", id, e);
                            return Mono.empty();
                        }))
                .collectList();
    }

    /** Crée l'essai sans fin du locataire s'il n'en a pas ; rend le locataire si créé, vide sinon. */
    Mono<String> ensure(Tenant tenant) {
        return this.paymentMethods.findPaymentMethods(tenant)
                .filter(pm -> pm.getDetails() instanceof TrialDetails trial && trial.withoutLimit())
                .hasElements()
                .flatMap(present -> {
                    if (present) {
                        return Mono.empty();
                    }
                    TrialDetails details = new TrialDetails();
                    details.setUnlimited(true);
                    PaymentMethod trial = new PaymentMethod();
                    trial.setId(UUID.randomUUID().toString());
                    trial.setProvider("platform");
                    trial.setStatus(Constants.SUCCEEDED);
                    trial.setFavorite(true);
                    trial.setDetails(details);
                    trial.setCreated(this.instantFactory.now());
                    trial.setUpdated(this.instantFactory.now());
                    return this.paymentMethods.createPaymentMethod(tenant, trial)
                            .flatMap(created -> this.paymentMethods.updateFavoritePaymentMethod(tenant, created)
                                    .thenReturn(tenant.getId()))
                            .doOnNext(id -> log.info("essai sans fin {} pour le locataire {} (graal.billing.unlimited-trial-tenants)",
                                    CREATED, id));
                });
    }

    @Override
    public void start() {
        if (!this.mode.isSaas() || this.tenantIds.isEmpty()) {
            return;
        }
        if (!active()) {
            log.info("essais sans fin : coupés (graal.billing.unlimited-trial-interval={})", this.interval);
            return;
        }
        log.info("essais sans fin assurés pour {} toutes les {}", this.tenantIds, this.interval);
        Duration first = this.interval.compareTo(Duration.ofMinutes(1)) < 0 ? this.interval : Duration.ofMinutes(1);
        this.loop = Flux.interval(first, this.interval, Schedulers.boundedElastic())
                .onBackpressureDrop()
                .concatMap(t -> reconcile()
                        .onErrorResume(e -> {
                            log.error("essais sans fin : passage en échec", e);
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
