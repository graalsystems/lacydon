package graal.systems.iam.domain;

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

import graal.systems.core.*;
import graal.systems.core.date.InstantFactory;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.iam.adapter.LocalApplicationRepositoryAdapter;
import graal.systems.iam.adapter.RemoteApplicationRegistryAdapter;
import graal.systems.iam.port.ApplicationManagerInputPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.function.Tuple2;

import java.time.Instant;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class ApplicationManager implements ApplicationManagerInputPort {

    private final InstantFactory instantFactory;
    private final LocalApplicationRepositoryAdapter localApplicationRepositoryAdapter;
    private final RemoteApplicationRegistryAdapter remoteApplicationRegistryAdapter;
    private final RbacService rbacService;

    // SEC-10 (2026-10-06) : aucune lecture ne relit plus le secret du client Keycloak. Chaque GET /applications
    // (liste, par id, par nom, par id distant) appelait `enrichApplicationFromRemoteData`, qui allait chercher
    // le secret dans Keycloak et le rendait EN CLAIR (`remote_application_secret`) — et sortait en 400
    // APPLICATION_CREATION_FAILED dès que Keycloak ne répondait pas. Le secret est rendu UNE fois, à la
    // création (POST /applications) ; perdu, l'application se supprime et se recrée.
    @Override
    public Mono<Application> findApplicationByRemoteApplicationId(Tenant tenant, String remoteApplicationId) {
        return this.localApplicationRepositoryAdapter.findApplicationByRemoteApplicationId(tenant, remoteApplicationId);
    }

    @Override
    public Flux<Application> findApplications(Tenant tenant) {
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .flatMapMany(a -> {
                    InternalAuthentication authentication = (InternalAuthentication) a;
                    if (AuthenticationType.USER.equals(authentication.getType())) {
                        return this.localApplicationRepositoryAdapter.findApplicationsByUser(tenant, authentication.getUser().getId());
                    }
                    return Mono.error(SharedErrorCodes.G_UNAUTHORIZED.wrapAsException());
                });

    }

    /** L'appelant, et s'il est l'administrateur de la PLATEFORME (2026-10-03 ; avant, tout jeton du realm admin). */
    private Mono<Tuple2<InternalAuthentication, Boolean>> isAdmin() {
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .map(a -> (InternalAuthentication) a)
                .zipWith(this.rbacService.isPlatformAdministrator());
    }

    @Override
    public Mono<Application> findApplicationByName(Tenant tenant, String name) {
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .flatMap(a -> {
                    InternalAuthentication authentication = (InternalAuthentication) a;
                    if (AuthenticationType.USER.equals(authentication.getType())) {
                        return this.localApplicationRepositoryAdapter.findApplicationByName(tenant, name, authentication.getUser().getId());
                    }
                    return Mono.error(SharedErrorCodes.G_UNAUTHORIZED.wrapAsException());
                });
    }

    @Override
    public Mono<Application> findApplicationById(Tenant tenant, String id) {
        return isAdmin()
                .flatMap(t2 -> {
                    if (t2.getT2()) {
                        return this.localApplicationRepositoryAdapter.findApplicationById(tenant, id);
                    } else {
                        InternalAuthentication authentication = t2.getT1();
                        if (AuthenticationType.USER.equals(authentication.getType())) {
                            return this.localApplicationRepositoryAdapter.findApplicationById(tenant, id, authentication.getUser().getId());
                        }
                        return Mono.error(SharedErrorCodes.G_UNAUTHORIZED.wrapAsException());
                    }
                });
    }

    @Override
    public Mono<Application> createApplication(Tenant tenant, Application application) {
        Instant now = this.instantFactory.now();
        application.setUpdated(now);
        application.setCreated(now);
        application.setId(UUID.randomUUID().toString());
        // TODO Transaction
        return ReactiveSecurityContextHolder.getContext()
                .map(SecurityContext::getAuthentication)
                .flatMap(a -> {
                    InternalAuthentication authentication = (InternalAuthentication) a;
                    if (AuthenticationType.USER.equals(authentication.getType())) {
                        application.setUserId(authentication.getUser().getId());
                        return this.remoteApplicationRegistryAdapter.createApplication(tenant, application)
                                .onErrorStop()
                                .flatMap(remoteApplication -> this.localApplicationRepositoryAdapter.createApplication(tenant, remoteApplication))
                                .onErrorContinue((error, application1) -> {
                                    this.remoteApplicationRegistryAdapter.deleteApplication(tenant, application);
                                });
                    }
                    return Mono.error(SharedErrorCodes.G_UNAUTHORIZED.wrapAsException());
                });

    }


    @Override
    public Mono<Application> deleteApplicationById(Tenant tenant, String id) {
        // Audit du 2026-10-03 : AUCUN droit n'était vérifié — tout utilisateur du locataire supprimait
        // l'application (l'agent) d'un autre. Son propriétaire la supprime ; sinon /application/delete
        // sur elle (le Tenant Administrator, /*).
        return this.localApplicationRepositoryAdapter.findApplicationById(tenant, id)
                .flatMap(application -> ReactiveSecurityContextHolder.getContext()
                        .map(SecurityContext::getAuthentication)
                        .map(a -> a instanceof InternalAuthentication internal && internal.getUser() != null
                                && application.getUserId() != null && application.getUserId().equals(internal.getUser().getId()))
                        .defaultIfEmpty(false)
                        .flatMap(owner -> {
                            Mono<Application> delete = Mono.defer(() -> this.remoteApplicationRegistryAdapter.deleteApplication(tenant, application)
                                    .then(this.localApplicationRepositoryAdapter.deleteApplicationById(tenant, id))
                                    // Dette 17 : ses affectations (principal « client », son id) et celles posées
                                    // sur elle, APRÈS la suppression.
                                    .then(Mono.defer(() -> this.rbacService.forgetPrincipal(tenant, "client", application.getId())))
                                    .then(Mono.defer(() -> this.rbacService.forgetResource(tenant, CommonActions.APPLICATION, application.getId())))
                                    .thenReturn(application));
                            return owner ? delete
                                    : this.rbacService.doIfPermission(tenant, CommonActions.APPLICATION, application.getId(), CommonActions.APPLICATION_DELETE, delete);
                        }));
    }
}
