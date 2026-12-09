package graal.systems.system.adapter;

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

import graal.systems.system.Enrollment;
import graal.systems.core.Tenant;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public interface EnrollmentRepositoryAdapter {

    Flux<Enrollment> findAllEnrollments(Tenant tenant);

    Mono<Page<Enrollment>> findAllEnrollments(Tenant tenant, Pageable pageable);

    Mono<Enrollment> findEnrollmentById(Tenant tenant, String id);

    Mono<Enrollment> createEnrollment(Tenant tenant, Enrollment enrollment);

    Mono<Void> deleteEnrollment(Tenant tenant, Enrollment enrollment);

    /**
     * Consomme l'enrôlement : le supprime et dit si CETTE requête l'a supprimé (ADR 0027, revue du
     * 2026-10-01 point 6). Deux POST /devices simultanés du même certificat : un seul obtient vrai.
     */
    Mono<Boolean> consumeEnrollment(Tenant tenant, String enrollmentId);

}
