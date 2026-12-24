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

/** A MapReduce job, local {@code hadoop jar} (register §0): image {@code hadoop}. */
@Getter
@Setter
public class MapReduceOptions extends JvmOptions {
}
