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
 * The edge enrollment code (ADR 0085 §7): 8 characters {@code [A-Z2-9]}, single use, 24 h,
 * stored as a digest only. Set on the enrollment that {@code POST /enrollments} has just created
 * ({@link Enrollment#getCode()}, {@link Enrollment#getInstallCommand()}), returned only once.
 */
public interface EdgeEnrollmentCodeAdapter {

    /** The enrollment, with its code and its installation command; unchanged if agent mode is switched off. */
    Mono<Enrollment> issueCode(Tenant tenant, Enrollment enrollment);
}
