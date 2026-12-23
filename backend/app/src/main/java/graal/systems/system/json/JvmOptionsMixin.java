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

/** The JSON names of the JVM base ({@code JvmOptions}), inherited by its seven types. */
public abstract class JvmOptionsMixin {

    @JsonProperty("main_library")
    private Library mainLibrary;
    @JsonProperty("main_class_name")
    private String mainClassName;
}
