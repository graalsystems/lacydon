package graal.systems.test.ailleurs;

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
 * Des options Spark dont la classe vit dans un AUTRE paquet, sous un autre nom : ce que le
 * renommage {@code fr.layer4} vers {@code graal.systems} fera a toutes les classes d'options.
 * {@code GoldenTemplatesTest} verifie que le manifeste rendu n'en depend pas.
 */
public class SparkOptionsAilleurs extends SparkOptions {
}
