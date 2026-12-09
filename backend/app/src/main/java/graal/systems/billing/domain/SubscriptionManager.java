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

import graal.systems.billing.StandardErrorCodes;
import graal.systems.billing.Subscription;
import graal.systems.billing.adapter.SubscriptionRepositoryAdapter;
import graal.systems.billing.port.SubscriptionManagerInputPort;
import graal.systems.core.Tenant;
import graal.systems.core.date.InstantFactory;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class SubscriptionManager implements SubscriptionManagerInputPort {

    private final graal.systems.security.rbac.RbacService rbacService;

    private final SubscriptionRepositoryAdapter subscriptionRepositoryAdapter;
    private final InstantFactory instantFactory;

    /**
     * L'administrateur de la PLATEFORME (2026-10-03). Avant : tout jeton dont {@code iss} finit par
     * {@code realms/admin} — une Application ou une identité de job du locataire {@code graal-admin}
     * comprises, sans le rôle {@code platform-admin}. Garde : {@code PlatformAdministratorOnlyTest}.
     */
    private Mono<Boolean> isAdmin() {
        return this.rbacService.isPlatformAdministrator();
    }

    @Override
    public Flux<Subscription> findSubscriptions(Tenant tenant) {
        // L'abonnement du locataire (offre, société, contact) se lisait par tout membre (2026-10-05, masqué jusque-là
        // par un 500) : /tenant/admin, comme le reste de la facturation.
        return asTenantAdministrator(tenant, Mono.defer(() -> this.subscriptionRepositoryAdapter.findSubscriptions(tenant).collectList()))
                .flatMapMany(Flux::fromIterable);
    }

    @Override
    public Mono<Subscription> findSubscriptionById(Tenant tenant, String id) {
        return asTenantAdministrator(tenant, Mono.defer(() -> this.subscriptionRepositoryAdapter.findSubscriptionById(tenant, id)));
    }

    private <T> Mono<T> asTenantAdministrator(Tenant tenant, Mono<T> work) {
        return this.rbacService.doIfPermission(tenant, graal.systems.security.rbac.CommonActions.TENANT, tenant.getId(),
                graal.systems.security.rbac.CommonActions.TENANT_ADMIN, work);
    }

    @Override
    public Mono<Subscription> createSubscription(Tenant tenant, Subscription subscription) {
        return isAdmin().flatMap(isAdmin -> {
            if (isAdmin) {
                subscription.setId(UUID.randomUUID().toString());
                Instant now = this.instantFactory.now();
                subscription.setUpdated(now);
                subscription.setCreated(now);
                return this.subscriptionRepositoryAdapter.createSubscription(tenant, subscription);
            }
            return Mono.error(StandardErrorCodes.UNAUTHORIZED.wrapAsException());
        });
    }

    /**
     * {@code PATCH /subscriptions/{id}} (2026-10-06). Administrateur de la plateforme seul (comme le
     * legacy, la création et la suppression). Identifiant et date de création immuables ; un
     * contact sans adresse de courriel est refusé (c'est là que partent l'avis de facturation et la
     * facture). {@code updated} est posé ici, jamais lu du patch.
     */
    @Override
    public Mono<Subscription> updateSubscription(Tenant tenant, Subscription oldSubscription, Subscription newSubscription) {
        return isAdmin().flatMap(isAdmin -> {
            if (!isAdmin) {
                return Mono.<Subscription>error(StandardErrorCodes.UNAUTHORIZED.wrapAsException());
            }
            String invalid = invalidPatch(oldSubscription, newSubscription);
            if (invalid != null) {
                return Mono.<Subscription>error(StandardErrorCodes.SUBSCRIPTION_INVALID.wrapAsException(oldSubscription.getId(), invalid));
            }
            newSubscription.setUpdated(this.instantFactory.now());
            return this.subscriptionRepositoryAdapter.updateSubscription(tenant, newSubscription);
        });
    }

    /** La raison du refus d'un abonnement patché, ou {@code null}. */
    static String invalidPatch(Subscription oldSubscription, Subscription newSubscription) {
        if (!java.util.Objects.equals(oldSubscription.getId(), newSubscription.getId())) {
            return "id can not be changed";
        }
        if (!java.util.Objects.equals(oldSubscription.getCreated(), newSubscription.getCreated())) {
            return "created can not be changed";
        }
        if (newSubscription.getContact() == null || newSubscription.getContact().getEmail() == null
                || newSubscription.getContact().getEmail().isBlank()) {
            return "contact.email is mandatory";
        }
        return null;
    }

    @Override
    public Mono<Subscription> deleteSubscriptionById(Tenant tenant, String subscriptionId) {
        return isAdmin().flatMap(isAdmin -> {
            if (isAdmin) {
                return this.findSubscriptionById(tenant, subscriptionId)
                        .flatMap(s -> this.subscriptionRepositoryAdapter.deleteSubscription(tenant, s)
                                .thenReturn(s))
                        ;
            }
            return Mono.error(StandardErrorCodes.UNAUTHORIZED.wrapAsException());
        });
    }
}
