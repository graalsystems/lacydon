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
 * {@code instance_type} d'un flux GÉRÉ : le champ est déclaré par {@link graal.systems.system.ManagedStreamOptions},
 * et l'annotation de {@link StreamOptionsMixin} (posée sur la classe mère, qui ne le déclare pas) ne
 * l'atteignait pas — il sortait en {@code instanceType} (2026-10-19, contrat des flux gérés).
 */
public abstract class ManagedStreamOptionsMixin {
    @JsonProperty("instance_type")
    private String instanceType;
}
