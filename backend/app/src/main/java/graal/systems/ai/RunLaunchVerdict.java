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
 * The launch is allowed; {@code timeoutSeconds}, if set, is the deadline to IMPOSE on the run (shorter than
 * the job's), {@code null}: the job's stays.
 */
public record RunLaunchVerdict(Long timeoutSeconds) {

    public static final RunLaunchVerdict UNRESTRICTED = new RunLaunchVerdict(null);
}
