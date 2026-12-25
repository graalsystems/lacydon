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
 * Narrows what a reader sees of a table they may read (ADR 0133). Zero or one bean of this type.
 *
 * <p>The platform decides WHO reads a table, from its rights, and asks this policy only afterwards: a policy never opens an
 * access. It is asked at each query, before the first row, for each table the engine is about to read, and before the files
 * of a table are opened without the engine: files are not filtered, so they are refused as soon as the answer is not
 * {@linkplain LakeRestrictions#isEmpty() empty}.</p>
 *
 * <p>An error, an empty {@code Mono}, a late answer (5 seconds) or a mask on a column that {@link LakeTable#columns()} does not
 * list refuses the read. The message of an {@link graal.systems.core.InternalException} is for the reader; any other error
 * only goes to the logs. An expression the engine cannot evaluate makes the query fail: nothing is returned in clear by
 * default.</p>
 *
 * <p>The row filters must not depend on {@code columns} being complete: the engine asks for them apart from the masks.</p>
 */
public interface LakeAccessPolicy {

    Mono<LakeRestrictions> restrictionsOf(LakeReader reader, LakeTable table);
}
