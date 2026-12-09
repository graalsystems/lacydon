package graal.systems.ai;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

/**
 * Le lancement est permis ; {@code timeoutSeconds}, s'il est posé, est l'échéance à IMPOSER au run (plus courte que
 * celle du job), {@code null} : celle du job reste.
 */
public record RunLaunchVerdict(Long timeoutSeconds) {

    public static final RunLaunchVerdict UNRESTRICTED = new RunLaunchVerdict(null);
}
