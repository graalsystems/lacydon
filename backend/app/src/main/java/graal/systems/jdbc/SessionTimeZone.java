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
 * Toute session PostgreSQL ouverte par graal-api tourne en {@code TimeZone=UTC}, quel que soit le
 * réglage du serveur ou de la JVM (ADR 0031, étape 1, 2026-10-03).
 *
 * <p>Les colonnes de date sont des {@code timestamp} sans fuseau, écrits en UTC. Le {@code TimeZone}
 * de la session décide de la conversion d'un {@code timestamptz} vers elles (et inversement) : il
 * vaut aujourd'hui UTC parce que le serveur l'est (local, Spilo de dev) — un invariant que rien
 * n'imposait. La migration en {@code timestamptz} (étape 4) s'appuie sur lui pendant qu'une ancienne
 * réplique écrit encore en OID {@code TIMESTAMP}.</p>
 */
public final class SessionTimeZone {

    /** Paramètre de démarrage de la session, côté r2dbc-postgresql ({@code options}). */
    public static final Map<String, String> R2DBC_OPTIONS = Map.of("TimeZone", "UTC");

    private SessionTimeZone() {
    }

    /**
     * Met une connexion JDBC en UTC, à son ouverture. PAS par la propriété {@code options=-c TimeZone=UTC} :
     * pgjdbc envoie de lui-même un paramètre {@code TimeZone} (celui de la JVM), qui l'emporte —
     * mesuré le 2026-10-03, JVM en Europe/Paris : la session restait en Europe/Paris.
     */
    public static Connection jdbc(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("set time zone 'UTC'");
        }
        return connection;
    }
}
