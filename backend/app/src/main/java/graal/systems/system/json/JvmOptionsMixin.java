package graal.systems.system.json;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.fasterxml.jackson.annotation.JsonProperty;
import graal.systems.system.Library;

/** Les noms JSON du socle JVM ({@code JvmOptions}), hérités par ses sept types. */
public abstract class JvmOptionsMixin {

    @JsonProperty("main_library")
    private Library mainLibrary;
    @JsonProperty("main_class_name")
    private String mainClassName;
}
