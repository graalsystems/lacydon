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
    private final TenantAdministrators administrators;

    // SEC-10 (2026-10-06): no read reads back the Keycloak client secret any more. Every GET /applications
    // (list, by id, by name, by remote id) called `enrichApplicationFromRemoteData`, which fetched
    // the secret from Keycloak and returned it IN CLEAR TEXT (`remote_application_secret`) — and came out as a 400
    // APPLICATION_CREATION_FAILED as soon as Keycloak did not answer. The secret is returned ONCE, at
    // creation (POST /applications); if lost, the application is deleted and recreated.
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

    /** The caller, and whether they are the PLATFORM administrator (2026-10-03; before, any admin realm token). */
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
        // Audit of 2026-10-03: NO permission was checked — any user of the tenant could delete
        // another's application (agent). Its owner deletes it; otherwise /application/delete
        // on it (the Tenant Administrator, /*).
        return this.localApplicationRepositoryAdapter.findApplicationById(tenant, id)
                .flatMap(application -> ReactiveSecurityContextHolder.getContext()
                        .map(SecurityContext::getAuthentication)
                        .map(a -> a instanceof InternalAuthentication internal && internal.getUser() != null
                                && application.getUserId() != null && application.getUserId().equals(internal.getUser().getId()))
                        .defaultIfEmpty(false)
                        .flatMap(owner -> {
                            Mono<Application> delete = Mono.defer(() -> this.remoteApplicationRegistryAdapter.deleteApplication(tenant, application)
                                    .then(this.localApplicationRepositoryAdapter.deleteApplicationById(tenant, id))
                                    // Debt 17: its assignments (principal "client", its id) and those set
                                    // on it, AFTER the deletion.
                                    .then(Mono.defer(() -> this.rbacService.forgetPrincipal(tenant, "client", application.getId())))
                                    .then(Mono.defer(() -> this.rbacService.forgetResource(tenant, CommonActions.APPLICATION, application.getId())))
                                    .thenReturn(application));
                            return owner ? delete
                                    : this.rbacService.doIfPermission(tenant, CommonActions.APPLICATION, application.getId(), CommonActions.APPLICATION_DELETE,
                                    this.administrators.protectClient(tenant, application.getId(), delete));
                        }));
    }
}
