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

/** A Spring Cloud Data Flow task (Spring Cloud Task) launched by graal, without an SCDF server: generic JVM pod, {@code jvm} image. {@code taskName} becomes {@code spring.cloud.task.name}. */
@Getter
@Setter
public class SpringCloudDataFlowOptions extends JvmOptions {
    /** {@code spring.cloud.task.name}; empty = the job name. */
    private String taskName;
}
