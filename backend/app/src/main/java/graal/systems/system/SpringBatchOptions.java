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

/** A Spring Batch application (registry §0): generic JVM pod, {@code jvm} image. */
@Getter
@Setter
public class SpringBatchOptions extends JvmOptions {
}
