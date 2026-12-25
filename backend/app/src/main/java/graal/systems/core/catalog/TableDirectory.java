package graal.systems.core.catalog;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

/** A directory ({@code s3://bucket/…/}) where a table of the engine keeps its files, or kept them until it was dropped. */
public record TableDirectory(TableEngine table, String directory) {
}
