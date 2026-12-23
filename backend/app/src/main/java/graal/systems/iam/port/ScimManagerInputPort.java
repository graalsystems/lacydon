package graal.systems.iam.port;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.iam.ScimConfiguration;
import graal.systems.iam.ScimGroup;
import graal.systems.iam.ScimGroupChange;
import graal.systems.iam.ScimToken;
import graal.systems.iam.ScimUser;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * A tenant's SCIM provisioning (ADR 0121): the administration of its token (Tenant Administrator,
 * {@code /tenant/admin}) and the SCIM server itself, authenticated by that token and not by a JWT.
 */
public interface ScimManagerInputPort {

    // --- administration (tenant JWT, /tenant/admin) -----------------------------------------------------

    /** The configuration, or an unarmed configuration if the tenant has none. */
    Mono<ScimConfiguration> findConfiguration(Tenant tenant);

    /** Chooses (or removes, {@code null}) the linking identity provider. */
    Mono<ScimConfiguration> updateConfiguration(Tenant tenant, String identityProviderId);

    /** Creates or rotates the token: the old one stops immediately. The token is only returned here. */
    Mono<ScimToken> rotateToken(Tenant tenant);

    /** Disarms: no token accepted any more; provisioned accounts remain. */
    Mono<Boolean> deleteConfiguration(Tenant tenant);

    // --- SCIM server (tenant SCIM token) ---------------------------------------------------------------

    /**
     * The tenant if {@code authorization} carries ITS SCIM token; otherwise {@code ScimException} 401, THE SAME for
     * an unknown tenant, an unarmed SCIM, a token missing or wrong. Constant-time comparison.
     */
    Mono<Tenant> authenticate(String tenantId, String authorization);

    Flux<ScimUser> findUsers(Tenant tenant);

    Mono<ScimUser> findUser(Tenant tenant, String id);

    Mono<ScimUser> createUser(Tenant tenant, ScimUser user);

    /** Replaces the user's SCIM state ({@code PUT}, or {@code PATCH} already applied); {@code null}: unchanged. */
    Mono<ScimUser> replaceUser(Tenant tenant, String id, ScimUser user);

    /** Empty if the user is unknown. */
    Mono<Boolean> deleteUser(Tenant tenant, String id);

    Flux<ScimGroup> findGroups(Tenant tenant, boolean members);

    Mono<ScimGroup> findGroup(Tenant tenant, String id, boolean members);

    Mono<ScimGroup> createGroup(Tenant tenant, ScimGroup group);

    Mono<ScimGroup> updateGroup(Tenant tenant, String id, ScimGroupChange change);

    /** Empty if the group is unknown (or not managed by SCIM). */
    Mono<Boolean> deleteGroup(Tenant tenant, String id);
}
