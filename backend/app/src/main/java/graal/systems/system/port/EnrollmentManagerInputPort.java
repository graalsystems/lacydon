package graal.systems.system.port;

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
import reactor.core.publisher.Mono;

public interface EnrollmentManagerInputPort {

    Mono<Page<Enrollment>> findEnrollments(Tenant tenant, Pageable pageable);

    Mono<Enrollment> findEnrollmentById(Tenant tenant, String id);

    Mono<Enrollment> createEnrollment(Tenant tenant, Enrollment enrollment);

    Mono<Enrollment> deleteEnrollmentById(Tenant tenant, String id);
}
