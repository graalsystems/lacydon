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

/** Une tâche Spring Cloud Data Flow (Spring Cloud Task) lancée par graal, sans serveur SCDF : pod JVM générique, image {@code jvm}. {@code taskName} devient {@code spring.cloud.task.name}. */
@Getter
@Setter
public class SpringCloudDataFlowOptions extends JvmOptions {
    /** {@code spring.cloud.task.name} ; vide = le nom du job. */
    private String taskName;
}
