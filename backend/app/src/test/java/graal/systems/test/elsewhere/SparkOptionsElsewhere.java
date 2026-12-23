package graal.systems.test.elsewhere;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.SparkOptions;

/**
 * Spark options whose class lives in ANOTHER package, under another name: what the
 * {@code fr.layer4} to {@code graal.systems} rename will do to all the options classes.
 * {@code GoldenTemplatesTest} checks that the rendered manifest does not depend on it.
 */
public class SparkOptionsElsewhere extends SparkOptions {
}
