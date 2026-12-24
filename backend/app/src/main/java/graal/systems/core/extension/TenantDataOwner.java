package graal.systems.core.extension;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import reactor.core.publisher.Mono;

/**
 * What an add-on module keeps about an organization, erased with it (ADR 0130). Zero or more beans.
 *
 * <p>The identifiers of organizations are reused: a row left behind would be inherited by the next organization of
 * the same name.</p>
 *
 * <p>Called once when the organization is deleted, after the platform has erased its own data. A failure is logged and
 * does not stop the deletion. A module that is not installed that day is not called.</p>
 */
@FunctionalInterface
public interface TenantDataOwner {

    Mono<Void> forget(Tenant tenant);
}
