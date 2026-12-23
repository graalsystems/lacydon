package graal.systems.system.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import reactor.core.publisher.Mono;

import java.time.Instant;

/**
 * Who uploaded a library ({@code s_system.library_owner}, debt 59). A library uploaded
 * before this register has no owner.
 */
public interface LibraryOwnerRepositoryAdapter {

    Mono<Void> recordOwner(String tenantId, String libraryId, String owner, Instant created);

    /** The owner, or empty if not recorded. */
    Mono<String> findOwner(String tenantId, String libraryId);

    Mono<Void> forget(String tenantId, String libraryId);
}
