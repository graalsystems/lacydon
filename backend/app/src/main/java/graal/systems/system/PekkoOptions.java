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

/** An Apache Pekko pipeline (successor of Akka under the Apache 2.0 license, Akka having moved to BSL): generic JVM pod, {@code jvm} image. The legacy type name {@code akka-data-pipeline} is kept. */
@Getter
@Setter
public class PekkoOptions extends JvmOptions {
}
