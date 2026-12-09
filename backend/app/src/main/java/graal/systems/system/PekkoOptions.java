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

/** Un pipeline Apache Pekko (successeur d'Akka sous licence Apache 2.0, Akka étant passé en BSL) : pod JVM générique, image {@code jvm}. Le nom de type legacy {@code akka-data-pipeline} est conservé. */
@Getter
@Setter
public class PekkoOptions extends JvmOptions {
}
