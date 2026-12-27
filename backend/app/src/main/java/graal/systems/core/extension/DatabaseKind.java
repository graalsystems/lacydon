package graal.systems.core.extension;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.util.Set;

/**
 * A kind of relational database that an add-on module declares, next to the ones the platform knows (ADR 0140).
 * Zero or more beans.
 *
 * <h2>A description, nothing else</h2>
 * <p>A kind opens no connection and receives neither a host, a name nor a password: the platform reads it once at
 * startup, checks it, and then does everything itself (destination policy, validation of what users type,
 * read-only session, time and size limits, secrets). It writes the address by replacing the placeholders of
 * {@link #address} with values it has validated.</p>
 *
 * <p>A kind the platform cannot accept stops the startup: a half-read description would open connections with
 * settings nobody reviewed. The JDBC driver is not part of the kind: it is on the class path, or the operator puts
 * it in the drivers directory.</p>
 */
public interface DatabaseKind {

    /** How the connection is encrypted: the values of {@code ssl_mode}. */
    enum Encryption {
        DISABLE, REQUIRE, VERIFY
    }

    /** Whether the address names a database. */
    enum DatabaseName {
        NONE, OPTIONAL, REQUIRED
    }

    /** What a connection of this kind may be used for. */
    enum Use {
        /** The test of a connection. */
        TEST,
        /** The list of tables and the first rows of a table. */
        BROWSE,
        /** A data warehouse queried from the SQL page. */
        WAREHOUSE,
        /** The variables a job receives: host, port, user, password, JDBC address. */
        JOBS
    }

    /** Stable identifier, {@code [a-z][a-z0-9-]{0,31}}, never one of the platform's own types. */
    String id();

    /** The name people read. */
    String label();

    /** The class of the JDBC driver: it opens the connections of this kind, and no other does. */
    String driverClass();

    /** What the operator does when the driver is missing. One or two sentences. */
    String driverInstructions();

    /** False when nobody has run this kind against a real server: the API and the console say so. */
    boolean verified();

    DatabaseName databaseName();

    Set<Use> uses();

    /**
     * The encryption modes this kind knows, at least one. A connection without {@code ssl_mode} gets the strongest
     * of them.
     */
    Set<Encryption> encryptions();

    /** The port of a connection that gives none, for this mode. */
    int defaultPort(Encryption encryption);

    /**
     * The JDBC address of this mode, as a template. It starts with {@code jdbc:<name>://{host}}, followed by
     * {@code :{port}} or by {@code /}. The placeholders are {@code {host}}, {@code {port}}, {@code {database}} and
     * {@code {schema}}; {@code {host}} and {@code {port}} appear exactly once. A part between square brackets is
     * dropped when the value it names is absent: {@code [,DATABASE={database}]}.
     *
     * <p>All the driver settings are written here, as parameters of the address, so that the platform and a job
     * connect in the same way. The platform refuses a template that writes a second address (no dot, colon or
     * {@code @} after the host), a credential, or a parameter that loads a class, reads a file or reaches another
     * server.</p>
     *
     * <p>The destination policy applies to the host of the connection. A driver may also go where the SERVER sends it
     * (redirection, client reroute, list of replicas): the address turns that off. The platform does it for the
     * drivers it uses itself, whichever kind names them. A driver that has no setting for it cannot serve a kind: the
     * platform refuses the ones it knows (Trino, Presto, Snowflake). For any other driver, the module checks it.</p>
     */
    String address(Encryption encryption);

    /**
     * True when the database named by a connection is a namespace of tables in the driver's metadata (and not a
     * catalog): the list of tables is then limited to it when the connection names no schema.
     */
    default boolean databaseIsSchema() {
        return false;
    }
}
