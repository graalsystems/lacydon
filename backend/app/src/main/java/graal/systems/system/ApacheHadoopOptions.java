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

/** A local {@code hadoop jar} (register §0): image {@code hadoop}, {@code mapreduce.framework.name=local}. */
@Getter
@Setter
public class ApacheHadoopOptions extends JvmOptions {
}
