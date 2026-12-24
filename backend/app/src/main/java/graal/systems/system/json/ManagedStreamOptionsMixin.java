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

/**
 * {@code instance_type} of a MANAGED stream: the field is declared by {@link
 * graal.systems.system.ManagedStreamOptions},
 * and the annotation of {@link StreamOptionsMixin} (placed on the parent class, which does not declare it) did
 * not
 * reach it — it came out as {@code instanceType} (2026-10-19, managed streams contract).
 */
public abstract class ManagedStreamOptionsMixin {
    @JsonProperty("instance_type")
    private String instanceType;
}
