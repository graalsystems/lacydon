package graal.systems.app.bridge;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Application;
import graal.systems.core.Identity;
import graal.systems.core.RoleAssignment;
import graal.systems.core.Tenant;
import graal.systems.core.User;
import graal.systems.iam.StandardErrorCodes;
import graal.systems.iam.port.ApplicationManagerInputPort;
import graal.systems.iam.port.IdentityManagerInputPort;
import graal.systems.iam.port.RoleManagerInputPort;
import graal.systems.iam.port.TenantManagerInputPort;
import graal.systems.iam.port.UserManagerInputPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * The bridges to the <strong>iam</strong> domain: users, identities, applications and
 * role assignments, read or written IN MEMORY by the seven domains that asked
 * {@code graal-api} for them over HTTP.
 *
 * <h2>What is replaced</h2>
 * <p>The {@code <domain>/extensions/remote-iam} modules (system, billing, code, firewall, meta,
 * notification, support): 16 adapters, 39 methods, all Feign calls to
 * {@code /api/v1/users}, {@code /identities}, {@code /applications}, {@code /remote/*} and
 * {@code /assignments} of the same process. The most exposed was {@code system}'s: the security
 * chain resolves the user of EVERY authenticated request through
 * {@code UserRepositoryAdapter.findUserByRemoteUserId} — one HTTP self-call per request, the one that
 * ended in {@code Read timed out} under the load of the live Playwright suite
 * ({@code backend/CLAUDE.md}, "Reactive and execution threads").</p>
 *
 * <h2>Same semantics as the HTTP call, check by check</h2>
 * <p>Each method reproduces what the iam REST handler did with the request, in the same
 * order:</p>
 * <ol>
 *   <li><strong>Identity</strong>: the call runs under the authentication that the internal token
 *       produced ({@link InternalCall}) — never under the caller's;</li>
 *   <li><strong>Tenant</strong>: it is re-read by iam's {@link TenantManagerInputPort} from
 *       its identifier, as {@code TenantWebArgumentResolver} did with
 *       the {@code X-Tenant} header; unknown, it returns {@code TENANT_NOT_FOUND};</li>
 *   <li><strong>Authorization</strong>: none in the handlers of these routes; that of the
 *       domain managers (RBAC, {@code isAdmin()} by issuer) applies as is, since it is
 *       the manager that is called, under the same identity;</li>
 *   <li><strong>Absence</strong>: where the handler answered 404 ({@code USER_NOT_FOUND},
 *       {@code IDENTITY_NOT_FOUND}, {@code APPLICATION_NOT_FOUND}), the Feign adapter received
 *       that error and rethrew it as an {@code InternalException} with the same code
 *       ({@code FeignExceptionUtils.wrap}): the bridge throws the same.</li>
 * </ol>
 *
 * <h2>Accepted deviations, all toward accuracy</h2>
 * <ul>
 *   <li>{@code User.remoteUserId}: the generated exchange model did not carry this field, so it
 *       always came back {@code null} to the caller (this is the cause of debt 15 of
 *       {@code backend/CLAUDE.md}: "{@code GET /me} returns it as {@code null} while the database
 *       holds it"). The bridge returns the domain object, field included.</li>
 *   <li>A 4xx without a graal error body (a 401 from the security chain) came up as a
 *       raw {@code FeignException}; it has no reason to exist anymore, since the call no longer goes through
 *       the chain.</li>
 * </ul>
 */
@Configuration(proxyBeanMethods = false)
public class IamBridges {

    /** "Tenant Administrator" role of the catalog, assigned at sign-up ({@code CommonRoles}). */
    static final String TENANT_ADMINISTRATOR_ROLE = "0000-0000-0000-0001";

    private final InternalCall internalCall;
    private final TenantManagerInputPort tenants;
    private final UserManagerInputPort users;
    private final IdentityManagerInputPort identities;
    private final ApplicationManagerInputPort applications;
    private final RoleManagerInputPort roles;

    public IamBridges(InternalCall internalCall,
                      TenantManagerInputPort tenants,
                      UserManagerInputPort users,
                      IdentityManagerInputPort identities,
                      ApplicationManagerInputPort applications,
                      RoleManagerInputPort roles) {
        this.internalCall = internalCall;
        this.tenants = tenants;
        this.users = users;
        this.identities = identities;
        this.applications = applications;
        this.roles = roles;
    }

    // ── The operations, one per REST route formerly called ──────────────────────────────────────

    /** {@code GET /users/{id}}. */
    Mono<User> findUserById(Tenant tenant, String userId) {
        return this.internalCall.as(tenant.getId(), tenant(tenant)
                .flatMap(t -> this.users.findUserById(t, userId)
                        .switchIfEmpty(Mono.error(() -> StandardErrorCodes.USER_NOT_FOUND.wrapAsException(userId)))));
    }

    /** {@code GET /users}. */
    Flux<User> findUsers(Tenant tenant) {
        return this.internalCall.as(tenant.getId(), tenant(tenant)
                .flatMapMany(this.users::findUsers));
    }

    /** {@code GET /remote/users/{remote_user_id}}: creates the local user from Keycloak if missing. */
    Mono<User> findUserByRemoteUserId(Tenant tenant, String remoteUserId) {
        return this.internalCall.as(tenant.getId(), tenant(tenant)
                .flatMap(t -> this.users.findUserByRemoteUserId(t, remoteUserId)
                        .switchIfEmpty(Mono.error(() -> StandardErrorCodes.USER_NOT_FOUND.wrapAsException(remoteUserId)))));
    }

    /** {@code POST /users}: the callee receives a copy, as over HTTP ({@link BridgeCopies}). */
    Mono<User> createUser(Tenant tenant, User user) {
        return this.internalCall.as(tenant.getId(), tenant(tenant)
                .flatMap(t -> this.users.createUser(t, BridgeCopies.copy(user))));
    }

    /** {@code GET /identities/{id}}: {@code Internal} view, the issuer being the platform realm. */
    Mono<Identity> findIdentityById(Tenant tenant, String identityId) {
        return this.internalCall.as(tenant.getId(), tenant(tenant)
                .flatMap(t -> this.identities.findIdentityById(t, identityId)
                        .switchIfEmpty(Mono.error(() -> StandardErrorCodes.IDENTITY_NOT_FOUND.wrapAsException(identityId)))));
    }

    /** {@code GET /identities}. */
    Flux<Identity> findIdentities(Tenant tenant) {
        return this.internalCall.as(tenant.getId(), tenant(tenant)
                .flatMapMany(this.identities::findIdentities));
    }

    /** {@code GET /applications/{id}}: {@code ApplicationManager} opens everything to the platform issuer. */
    Mono<Application> findApplicationById(Tenant tenant, String applicationId) {
        return this.internalCall.as(tenant.getId(), tenant(tenant)
                .flatMap(t -> this.applications.findApplicationById(t, applicationId)
                        .switchIfEmpty(Mono.error(() -> StandardErrorCodes.APPLICATION_NOT_FOUND.wrapAsException(applicationId)))));
    }

    /** {@code GET /remote/applications/{remote_application_id}}. */
    Mono<Application> findApplicationByRemoteApplicationId(Tenant tenant, String remoteApplicationId) {
        return this.internalCall.as(tenant.getId(), tenant(tenant)
                .flatMap(t -> this.applications.findApplicationByRemoteApplicationId(t, remoteApplicationId)
                        .switchIfEmpty(Mono.error(() -> StandardErrorCodes.APPLICATION_NOT_FOUND.wrapAsException(remoteApplicationId)))));
    }

    /**
     * {@code POST /assignments}: the creator of a tenant becomes its administrator. The assignment
     * is built here, identically to the Feign adapter; the {@code tenantId} it added to it
     * does not exist in the domain type and was therefore not read by iam.
     */
    Mono<Void> createTenantAdminRoleAssignment(Tenant tenant, User user) {
        return this.internalCall.as(tenant.getId(), tenant(tenant)
                .flatMap(t -> {
                    RoleAssignment roleAssignment = new RoleAssignment();
                    roleAssignment.setRoleId(TENANT_ADMINISTRATOR_ROLE);
                    roleAssignment.setPrincipalId(user.getId());
                    roleAssignment.setPrincipalType("user");
                    roleAssignment.setResourceId(tenant.getId());
                    roleAssignment.setResourceType("tenant");
                    return this.roles.createRoleAssignment(t, roleAssignment);
                })
                .then());
    }

    /** What iam's {@code TenantWebArgumentResolver} did with the {@code X-Tenant} header. */
    private Mono<Tenant> tenant(Tenant tenant) {
        return this.tenants.findTenantById(tenant.getId())
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.TENANT_NOT_FOUND.wrapAsException(tenant.getId())));
    }

    // ── system ──────────────────────────────────────────────────────────────────────────────────

    /** The only iam bridge on the path of ALL requests: the security chain calls it. */
    @Bean
    public graal.systems.system.adapter.UserRepositoryAdapter systemUserRepositoryBridge() {
        return new graal.systems.system.adapter.UserRepositoryAdapter() {
            @Override
            public Flux<User> findUsers(Tenant tenant) {
                return IamBridges.this.findUsers(tenant);
            }

            @Override
            public Mono<User> findUserById(Tenant tenant, String id) {
                return IamBridges.this.findUserById(tenant, id);
            }

            @Override
            public Mono<User> findUserByRemoteUserId(Tenant tenant, String remoteUserId) {
                return IamBridges.this.findUserByRemoteUserId(tenant, remoteUserId);
            }
        };
    }

    @Bean
    public graal.systems.system.adapter.IdentityRepositoryAdapter systemIdentityRepositoryBridge() {
        return new graal.systems.system.adapter.IdentityRepositoryAdapter() {
            @Override
            public Flux<Identity> findIdentities(Tenant tenant) {
                return IamBridges.this.findIdentities(tenant);
            }

            @Override
            public Mono<Identity> findIdentityById(Tenant tenant, String id) {
                return IamBridges.this.findIdentityById(tenant, id);
            }
        };
    }

    @Bean
    public graal.systems.system.adapter.ApplicationRepositoryAdapter systemApplicationRepositoryBridge() {
        return new graal.systems.system.adapter.ApplicationRepositoryAdapter() {
            @Override
            public Mono<Application> findApplicationByRemoteApplicationId(Tenant tenant, String remoteApplicationId) {
                return IamBridges.this.findApplicationByRemoteApplicationId(tenant, remoteApplicationId);
            }

            @Override
            public Mono<Application> findApplicationById(Tenant tenant, String applicationId) {
                return IamBridges.this.findApplicationById(tenant, applicationId);
            }
        };
    }

    // ── support ─────────────────────────────────────────────────────────────────────────────────

    /** The only one of the seven that writes: sign-up creates the administrator of the new tenant. */
    @Bean
    public graal.systems.support.adapter.UserRepositoryAdapter supportUserRepositoryBridge() {
        return new graal.systems.support.adapter.UserRepositoryAdapter() {
            @Override
            public Flux<User> findUsers(Tenant tenant) {
                return IamBridges.this.findUsers(tenant);
            }

            @Override
            public Mono<User> findUserById(Tenant tenant, String id) {
                return IamBridges.this.findUserById(tenant, id);
            }

            @Override
            public Mono<User> createUser(Tenant tenant, User user) {
                return IamBridges.this.createUser(tenant, user);
            }

            @Override
            public Mono<User> findUserByRemoteUserId(Tenant tenant, String remoteUserId) {
                return IamBridges.this.findUserByRemoteUserId(tenant, remoteUserId);
            }
        };
    }

    @Bean
    public graal.systems.support.adapter.IdentityRepositoryAdapter supportIdentityRepositoryBridge() {
        return new graal.systems.support.adapter.IdentityRepositoryAdapter() {
            @Override
            public Flux<Identity> findIdentities(Tenant tenant) {
                return IamBridges.this.findIdentities(tenant);
            }

            @Override
            public Mono<Identity> findIdentityById(Tenant tenant, String id) {
                return IamBridges.this.findIdentityById(tenant, id);
            }
        };
    }

    @Bean
    public graal.systems.support.adapter.RoleAssignmentRepositoryAdapter supportRoleAssignmentRepositoryBridge() {
        return IamBridges.this::createTenantAdminRoleAssignment;
    }

    // ── billing, code, firewall, meta, notification: same two ports, read-only ───────────────────

    @Bean
    public graal.systems.billing.adapter.UserRepositoryAdapter billingUserRepositoryBridge() {
        return new graal.systems.billing.adapter.UserRepositoryAdapter() {
            @Override
            public Flux<User> findUsers(Tenant tenant) {
                return IamBridges.this.findUsers(tenant);
            }

            @Override
            public Mono<User> findUserById(Tenant tenant, String id) {
                return IamBridges.this.findUserById(tenant, id);
            }

            @Override
            public Mono<User> findUserByRemoteUserId(Tenant tenant, String remoteUserId) {
                return IamBridges.this.findUserByRemoteUserId(tenant, remoteUserId);
            }
        };
    }

    @Bean
    public graal.systems.billing.adapter.IdentityRepositoryAdapter billingIdentityRepositoryBridge() {
        return new graal.systems.billing.adapter.IdentityRepositoryAdapter() {
            @Override
            public Flux<Identity> findIdentities(Tenant tenant) {
                return IamBridges.this.findIdentities(tenant);
            }

            @Override
            public Mono<Identity> findIdentityById(Tenant tenant, String id) {
                return IamBridges.this.findIdentityById(tenant, id);
            }
        };
    }

    @Bean
    public graal.systems.code.adapter.UserRepositoryAdapter codeUserRepositoryBridge() {
        return new graal.systems.code.adapter.UserRepositoryAdapter() {
            @Override
            public Flux<User> findUsers(Tenant tenant) {
                return IamBridges.this.findUsers(tenant);
            }

            @Override
            public Mono<User> findUserById(Tenant tenant, String id) {
                return IamBridges.this.findUserById(tenant, id);
            }

            @Override
            public Mono<User> findUserByRemoteUserId(Tenant tenant, String remoteUserId) {
                return IamBridges.this.findUserByRemoteUserId(tenant, remoteUserId);
            }
        };
    }

    @Bean
    public graal.systems.code.adapter.IdentityRepositoryAdapter codeIdentityRepositoryBridge() {
        return new graal.systems.code.adapter.IdentityRepositoryAdapter() {
            @Override
            public Flux<Identity> findIdentities(Tenant tenant) {
                return IamBridges.this.findIdentities(tenant);
            }

            @Override
            public Mono<Identity> findIdentityById(Tenant tenant, String id) {
                return IamBridges.this.findIdentityById(tenant, id);
            }
        };
    }

    @Bean
    public graal.systems.firewall.adapter.UserRepositoryAdapter firewallUserRepositoryBridge() {
        return new graal.systems.firewall.adapter.UserRepositoryAdapter() {
            @Override
            public Flux<User> findUsers(Tenant tenant) {
                return IamBridges.this.findUsers(tenant);
            }

            @Override
            public Mono<User> findUserById(Tenant tenant, String id) {
                return IamBridges.this.findUserById(tenant, id);
            }

            @Override
            public Mono<User> findUserByRemoteUserId(Tenant tenant, String remoteUserId) {
                return IamBridges.this.findUserByRemoteUserId(tenant, remoteUserId);
            }
        };
    }

    @Bean
    public graal.systems.firewall.adapter.IdentityRepositoryAdapter firewallIdentityRepositoryBridge() {
        return new graal.systems.firewall.adapter.IdentityRepositoryAdapter() {
            @Override
            public Flux<Identity> findIdentities(Tenant tenant) {
                return IamBridges.this.findIdentities(tenant);
            }

            @Override
            public Mono<Identity> findIdentityById(Tenant tenant, String id) {
                return IamBridges.this.findIdentityById(tenant, id);
            }
        };
    }

    @Bean
    public graal.systems.meta.adapter.UserRepositoryAdapter metaUserRepositoryBridge() {
        return new graal.systems.meta.adapter.UserRepositoryAdapter() {
            @Override
            public Flux<User> findUsers(Tenant tenant) {
                return IamBridges.this.findUsers(tenant);
            }

            @Override
            public Mono<User> findUserById(Tenant tenant, String id) {
                return IamBridges.this.findUserById(tenant, id);
            }

            @Override
            public Mono<User> findUserByRemoteUserId(Tenant tenant, String remoteUserId) {
                return IamBridges.this.findUserByRemoteUserId(tenant, remoteUserId);
            }
        };
    }

    @Bean
    public graal.systems.meta.adapter.IdentityRepositoryAdapter metaIdentityRepositoryBridge() {
        return new graal.systems.meta.adapter.IdentityRepositoryAdapter() {
            @Override
            public Flux<Identity> findIdentities(Tenant tenant) {
                return IamBridges.this.findIdentities(tenant);
            }

            @Override
            public Mono<Identity> findIdentityById(Tenant tenant, String id) {
                return IamBridges.this.findIdentityById(tenant, id);
            }
        };
    }

    @Bean
    public graal.systems.notification.adapter.UserRepositoryAdapter notificationUserRepositoryBridge() {
        return new graal.systems.notification.adapter.UserRepositoryAdapter() {
            @Override
            public Flux<User> findUsers(Tenant tenant) {
                return IamBridges.this.findUsers(tenant);
            }

            @Override
            public Mono<User> findUserById(Tenant tenant, String id) {
                return IamBridges.this.findUserById(tenant, id);
            }

            @Override
            public Mono<User> findUserByRemoteUserId(Tenant tenant, String remoteUserId) {
                return IamBridges.this.findUserByRemoteUserId(tenant, remoteUserId);
            }
        };
    }

    @Bean
    public graal.systems.notification.adapter.IdentityRepositoryAdapter notificationIdentityRepositoryBridge() {
        return new graal.systems.notification.adapter.IdentityRepositoryAdapter() {
            @Override
            public Flux<Identity> findIdentities(Tenant tenant) {
                return IamBridges.this.findIdentities(tenant);
            }

            @Override
            public Mono<Identity> findIdentityById(Tenant tenant, String id) {
                return IamBridges.this.findIdentityById(tenant, id);
            }
        };
    }
}
