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
import graal.systems.iam.MfaPolicy;
import reactor.core.publisher.Mono;

/** F8.8 (2026-10-11) : la politique de double facteur du locataire, sous {@code /tenant/admin}. */
public interface MfaPolicyManagerInputPort {

    Mono<MfaPolicy> findPolicy(Tenant tenant);

    Mono<MfaPolicy> updatePolicy(Tenant tenant, MfaPolicy policy);

    /**
     * Resynchronise les comptes soumis au titre de {@code ADMINS} (apres une affectation ou un retrait
     * du role Tenant Administrator). Sans effet hors {@code ADMINS} ; jamais d'erreur propagee.
     */
    Mono<Void> resyncAdministrators(Tenant tenant);
}
