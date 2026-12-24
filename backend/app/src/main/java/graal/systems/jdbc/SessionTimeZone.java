package graal.systems.jdbc;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;

/**
 * Every PostgreSQL session opened by graal-api runs in {@code TimeZone=UTC}, whatever the
 * server or JVM setting (ADR 0031, step 1, 2026-10-03).
 *
 * <p>The date columns are {@code timestamp}s without time zone, written in UTC. The session's {@code TimeZone}
 * decides the conversion of a {@code timestamptz} to them (and back): it is
 * UTC today because the server is (local, dev Spilo) — an invariant that nothing
 * enforced. The migration to {@code timestamptz} (step 4) relies on it while an old
 * replica still writes with OID {@code TIMESTAMP}.</p>
 */
public final class SessionTimeZone {

    /** Session startup parameter, on the r2dbc-postgresql side ({@code options}). */
    public static final Map<String, String> R2DBC_OPTIONS = Map.of("TimeZone", "UTC");

    private SessionTimeZone() {
    }

    /**
     * Puts a JDBC connection in UTC, when it is opened. NOT through the property {@code options=-c TimeZone=UTC}:
     * pgjdbc sends a {@code TimeZone} parameter of its own (that of the JVM), which wins —
     * measured on 2026-10-03, JVM in Europe/Paris: the session stayed in Europe/Paris.
     */
    public static Connection jdbc(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("set time zone 'UTC'");
        }
        return connection;
    }
}
