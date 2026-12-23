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
 * A JVM program (job type registry, §0): a main jar, its class, system
 * properties. Foundation of the {@code spring-batch}, {@code spring-cloud-data-flow},
 * {@code akka-data-pipeline} (Apache Pekko), {@code beam}, {@code pulsar}, {@code apachehadoop} and
 * {@code apachemapreduce} types: each chooses its image and its launch line
 * ({@code jvm.run.sh.ftl}, {@code hadoop.jar.run.sh.ftl}, {@code pulsar.run.sh.ftl}).
 *
 * <p>Every value (class, properties, parameters) reaches the run script as ONE inert word
 * ({@code shq}, SEC-5): never interpreted by a shell.</p>
 */
@Getter
@Setter
public abstract class JvmOptions extends Options {
    /** The jar to launch (project library). Required. */
    private Library mainLibrary;
    /** The main class; empty = the {@code Main-Class} of the jar manifest. */
    private String mainClassName;
    /** {@code -D<key>=<value>} entries for the JVM. */
    private Map<String, String> properties;
}
