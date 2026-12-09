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
 * Les ponts vers le domaine <strong>iam</strong> : utilisateurs, identites, applications et
 * affectations de role, lus ou ecrits EN MEMOIRE par les sept domaines qui les demandaient a
 * {@code graal-api} en HTTP.
 *
 * <h2>Ce qui est remplace</h2>
 * <p>Les modules {@code <domaine>/extensions/remote-iam} (system, billing, code, firewall, meta,
 * notification, support) : 16 adaptateurs, 39 methodes, tous des appels Feign vers
 * {@code /api/v1/users}, {@code /identities}, {@code /applications}, {@code /remote/*} et
 * {@code /assignments} du meme processus. Le plus expose etait celui de {@code system} : la chaine
 * de securite resout l'utilisateur de CHAQUE requete authentifiee par
 * {@code UserRepositoryAdapter.findUserByRemoteUserId} — un auto-appel HTTP par requete, celui qui
 * tombait en {@code Read timed out} sous la charge de la suite Playwright live
 * ({@code backend/CLAUDE.md}, « Reactif et fils d'execution »).</p>
 *
 * <h2>Meme semantique que l'appel HTTP, controle par controle</h2>
 * <p>Chaque methode reproduit ce que le handler REST de iam faisait de la requete, dans le meme
 * ordre :</p>
 * <ol>
 *   <li><strong>Identite</strong> : l'appel s'execute sous l'authentification que le jeton interne
 *       produisait ({@link InternalCall}) — jamais sous celle de l'appelant ;</li>
 *   <li><strong>Locataire</strong> : il est relu par le {@link TenantManagerInputPort} de iam a
 *       partir de son identifiant, comme le faisait {@code TenantWebArgumentResolver} avec
 *       l'en-tete {@code X-Tenant} ; inconnu, il rend {@code TENANT_NOT_FOUND} ;</li>
 *   <li><strong>Autorisation</strong> : aucune dans les handlers de ces routes ; celle des
 *       gestionnaires (RBAC, {@code isAdmin()} par emetteur) s'applique telle quelle, puisque c'est
 *       le gestionnaire qui est appele, sous la meme identite ;</li>
 *   <li><strong>Absence</strong> : la ou le handler repondait 404 ({@code USER_NOT_FOUND},
 *       {@code IDENTITY_NOT_FOUND}, {@code APPLICATION_NOT_FOUND}), l'adaptateur Feign recevait
 *       cette erreur et la relevait en {@code InternalException} de meme code
 *       ({@code FeignExceptionUtils.wrap}) : le pont leve la meme.</li>
 * </ol>
 *
 * <h2>Ecarts assumes, tous dans le sens de l'exactitude</h2>
 * <ul>
 *   <li>{@code User.remoteUserId} : le modele d'echange genere ne portait pas ce champ, il revenait
 *       donc toujours {@code null} a l'appelant (c'est la cause de la dette 15 de
 *       {@code backend/CLAUDE.md} : « {@code GET /me} le rend {@code null} alors que la base le
 *       porte »). Le pont rend l'objet du domaine, champ compris.</li>
 *   <li>Un 4xx sans corps d'erreur graal (un 401 de la chaine de securite) remontait en
 *       {@code FeignException} brute ; il n'a plus de raison d'exister, l'appel ne traversant plus
 *       la chaine.</li>
 * </ul>
 */
@Configuration(proxyBeanMethods = false)
public class IamBridges {

    /** Role « Tenant Administrator » du catalogue, pose par l'inscription ({@code CommonRoles}). */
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

    // ── Les operations, une par route REST jadis appelee ────────────────────────────────────────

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

    /** {@code GET /remote/users/{remote_user_id}} : cree l'utilisateur local depuis Keycloak s'il manque. */
    Mono<User> findUserByRemoteUserId(Tenant tenant, String remoteUserId) {
        return this.internalCall.as(tenant.getId(), tenant(tenant)
                .flatMap(t -> this.users.findUserByRemoteUserId(t, remoteUserId)
                        .switchIfEmpty(Mono.error(() -> StandardErrorCodes.USER_NOT_FOUND.wrapAsException(remoteUserId)))));
    }

    /** {@code POST /users} : l'appele recoit une copie, comme par HTTP ({@link BridgeCopies}). */
    Mono<User> createUser(Tenant tenant, User user) {
        return this.internalCall.as(tenant.getId(), tenant(tenant)
                .flatMap(t -> this.users.createUser(t, BridgeCopies.copy(user))));
    }

    /** {@code GET /identities/{id}} : vue {@code Internal}, l'emetteur etant le realm plateforme. */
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

    /** {@code GET /applications/{id}} : {@code ApplicationManager} ouvre tout a l'emetteur plateforme. */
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
     * {@code POST /assignments} : le createur d'un locataire en devient administrateur. L'affectation
     * est construite ici, a l'identique de l'adaptateur Feign ; le {@code tenantId} qu'il y
     * ajoutait n'existe pas dans le type du domaine et n'etait donc pas lu par iam.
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

    /** Ce que {@code TenantWebArgumentResolver} de iam faisait de l'en-tete {@code X-Tenant}. */
    private Mono<Tenant> tenant(Tenant tenant) {
        return this.tenants.findTenantById(tenant.getId())
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.TENANT_NOT_FOUND.wrapAsException(tenant.getId())));
    }

    // ── system ──────────────────────────────────────────────────────────────────────────────────

    /** Le seul pont iam sur le chemin de TOUTES les requetes : la chaine de securite l'appelle. */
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

    /** Le seul des sept a ecrire : l'inscription cree l'administrateur du nouveau locataire. */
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

    // ── billing, code, firewall, meta, notification : memes deux ports, en lecture ───────────────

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
