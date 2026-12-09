package graal.systems.jdbc.cluster;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.sql.Connection;
import java.sql.SQLException;

/**
 * Ouvre une connexion JDBC DÉDIÉE, hors de tout pool : {@code LISTEN} et un verrou consultatif de
 * session ({@code pg_try_advisory_lock}) n'ont de sens que sur une connexion que personne d'autre
 * n'emprunte, et qui vit aussi longtemps que l'écoute ou le verrou.
 */
@FunctionalInterface
public interface JdbcConnections {

    Connection open() throws SQLException;
}
