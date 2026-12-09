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

import java.util.Map;

/**
 * Un programme JVM (registre des types de job, §0) : un jar principal, sa classe, des propriétés
 * système. Socle des types {@code spring-batch}, {@code spring-cloud-data-flow},
 * {@code akka-data-pipeline} (Apache Pekko), {@code beam}, {@code pulsar}, {@code apachehadoop} et
 * {@code apachemapreduce} : chacun choisit son image et sa ligne de lancement
 * ({@code jvm.run.sh.ftl}, {@code hadoop.jar.run.sh.ftl}, {@code pulsar.run.sh.ftl}).
 *
 * <p>Toute valeur (classe, propriétés, paramètres) arrive au script du run comme UN mot inerte
 * ({@code shq}, SEC-5) : jamais interprétée par un shell.</p>
 */
@Getter
@Setter
public abstract class JvmOptions extends Options {
    /** Le jar à lancer (bibliothèque du projet). Requis. */
    private Library mainLibrary;
    /** La classe principale ; vide = le {@code Main-Class} du manifeste du jar. */
    private String mainClassName;
    /** Des {@code -D<clé>=<valeur>} pour la JVM. */
    private Map<String, String> properties;
}
