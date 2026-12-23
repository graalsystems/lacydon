package graal.systems.iam.adapter;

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
import reactor.core.publisher.Mono;

public interface RemoteIdentityRegistryAdapter {

    Mono<Identity> createIdentity(Tenant tenant, Identity Identity);

    Mono<Void> deleteIdentity(Tenant tenant, Identity Identity);

    /**
     * Has the identity provider regenerate the secret of the identity's client and returns the
     * NEW secret, in clear text. The old one is refused as soon as the call returns.
     */
    Mono<String> regenerateSecret(Tenant tenant, Identity identity);

    /** The secret that Keycloak holds NOW for this client: serves to reconcile the database after a rotation. */
    Mono<String> readSecret(Tenant tenant, Identity identity);

}
