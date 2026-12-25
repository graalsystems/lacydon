/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */
package graal.systems.meta;

import graal.systems.core.Database;
import graal.systems.core.Layer;
import graal.systems.core.Table;

/** A table with the database and the layer that hold it. */
public record TablePlace(Layer layer, Database database, Table table) {
}
