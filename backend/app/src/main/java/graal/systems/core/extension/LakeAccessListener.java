package graal.systems.core.extension;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import reactor.core.publisher.Mono;

/**
 * Told of each read of the lake BEFORE it happens (ADR 0133): the read waits for every listener, and an error refuses it.
 * A module that keeps a journal can therefore promise that no read is missing from it.
 *
 * <p>For a query, a listener is told once or several times of the same table: what was read is the union of the columns. For
 * the files, it is told at each opening. Any number of beans of this type; without any, nothing is recorded and nothing
 * waits.</p>
 */
public interface LakeAccessListener {

    Mono<Void> beforeAccess(LakeTableAccess access);
}
