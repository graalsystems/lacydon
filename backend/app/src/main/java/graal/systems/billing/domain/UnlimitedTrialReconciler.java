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
 * The tenants in the list {@code graal.billing.unlimited-trial-tenants} ALWAYS have a trial with no end and no
 * ceiling
 * (2026-11-08: for instance the operator's own tenant, with no end date). #660 reserves the endless trial
 * to a HUMAN platform administrator, through the API: no machine token can set it. Here, the decision is in the
 * deployment configuration (chart values, reviewed and merged by
 * a human), not in a call: the {@code graal-seed} token gains nothing from it.
 *
 * <p>{@code saas} mode only (in {@code self-hosted}, payment methods answer 501). The leader replica
 * runs a pass at startup then every {@code interval}: a listed tenant created later receives its trial at the
 * next pass. Idempotent: an endless trial already present is not touched, nor is its favorite status (the
 * tenant may prefer another one). Once created, it becomes the favorite, as the requirement wants. Removing the
 * tenant
 * from the list does not remove the trial: that is an action of the platform administrator in the console.</p>
 */
@Slf4j
@Service
public class UnlimitedTrialReconciler implements SmartLifecycle {

    static final String CREATED = "created";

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

    /** {@code "operator, acme"} → {@code [operator, acme]}; empty → none. */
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

    /** A pass. Returns the tenants where a trial was created. A missing or failing tenant does not stop the others. */
    Mono<List<String>> reconcile() {
        if (!active() || !this.leadership.isLeader()) {
            return Mono.just(List.of());
        }
        return Flux.fromIterable(this.tenantIds)
                .concatMap(id -> this.tenants.findTenantById(id)
                        .flatMap(tenant -> SystemAuthentications.runAsSystem(ensure(tenant), tenant.getId(), this.issuers))
                        .onErrorResume(e -> {
                            log.error("endless trial of {}: failed, retried on the next pass", id, e);
                            return Mono.empty();
                        }))
                .collectList();
    }

    /** Creates the tenant's endless trial if it has none; returns the tenant if created, empty otherwise. */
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
                            .doOnNext(id -> log.info("endless trial {} for tenant {} (graal.billing.unlimited-trial-tenants)",
                                    CREATED, id));
                });
    }

    @Override
    public void start() {
        if (!this.mode.isSaas() || this.tenantIds.isEmpty()) {
            return;
        }
        if (!active()) {
            log.info("endless trials: disabled (graal.billing.unlimited-trial-interval={})", this.interval);
            return;
        }
        log.info("endless trials ensured for {} every {}", this.tenantIds, this.interval);
        Duration first = this.interval.compareTo(Duration.ofMinutes(1)) < 0 ? this.interval : Duration.ofMinutes(1);
        this.loop = Flux.interval(first, this.interval, Schedulers.boundedElastic())
                .onBackpressureDrop()
                .concatMap(t -> reconcile()
                        .onErrorResume(e -> {
                            log.error("endless trials: pass failed", e);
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
