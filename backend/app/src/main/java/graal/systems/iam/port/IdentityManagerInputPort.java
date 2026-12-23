package graal.systems.iam.port;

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

import graal.systems.core.Identity;
import graal.systems.core.Tenant;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public interface IdentityManagerInputPort {

    Flux<Identity> findIdentities(Tenant tenant);

    Mono<Identity> findIdentityByName(Tenant tenant, String name);

    Mono<Identity> findIdentityById(Tenant tenant, String id);

    Mono<Identity> createIdentity(Tenant tenant, Identity identity);

    Mono<Identity> updateIdentity(Tenant tenant, Identity oldIdentity, Identity newIdentity);

    Mono<Identity> deleteIdentityById(Tenant tenant, String id);

    /** Secret rotation: empty if the identity does not exist, else the identity with the NEW secret in clear text. */
    Mono<Identity> rotateIdentitySecret(Tenant tenant, String id);
}
