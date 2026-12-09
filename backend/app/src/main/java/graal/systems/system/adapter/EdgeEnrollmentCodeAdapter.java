package graal.systems.system.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.system.Enrollment;
import reactor.core.publisher.Mono;

/**
 * Le code d'enrôlement edge (ADR 0085 §7) : 8 caractères {@code [A-Z2-9]}, usage unique, 24 h,
 * stocké en empreinte seulement. Posé sur l'enrôlement que vient de créer {@code POST /enrollments}
 * ({@link Enrollment#getCode()}, {@link Enrollment#getInstallCommand()}), rendu une seule fois.
 */
public interface EdgeEnrollmentCodeAdapter {

    /** L'enrôlement, avec son code et sa commande d'installation ; inchangé si le mode agent est coupé. */
    Mono<Enrollment> issueCode(Tenant tenant, Enrollment enrollment);
}
