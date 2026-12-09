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

/** Une application Spring Batch (registre §0) : pod JVM générique, image {@code jvm}. */
@Getter
@Setter
public class SpringBatchOptions extends JvmOptions {
}
