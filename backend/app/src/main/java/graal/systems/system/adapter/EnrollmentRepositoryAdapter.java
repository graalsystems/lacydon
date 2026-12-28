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

import graal.systems.security.rbac.ReadableRows;
import graal.systems.system.Enrollment;
import graal.systems.core.Tenant;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public interface EnrollmentRepositoryAdapter {

    Flux<Enrollment> findAllEnrollments(Tenant tenant);

    Mono<Page<Enrollment>> findAllEnrollments(Tenant tenant, Pageable pageable, ReadableRows readable);

    Mono<Enrollment> findEnrollmentById(Tenant tenant, String id);

    Mono<Enrollment> createEnrollment(Tenant tenant, Enrollment enrollment);

    Mono<Void> deleteEnrollment(Tenant tenant, Enrollment enrollment);

    /**
     * Consumes the enrollment: deletes it and says whether THIS request deleted it (ADR 0027, review of
     * 2026-10-01 item 6). Two simultaneous POST /devices of the same certificate: only one gets true.
     */
    Mono<Boolean> consumeEnrollment(Tenant tenant, String enrollmentId);

}
