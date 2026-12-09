package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.Getter;
import lombok.Setter;

/** Un job MapReduce, {@code hadoop jar} en local (registre §0) : image {@code hadoop}. */
@Getter
@Setter
public class MapReduceOptions extends JvmOptions {
}
