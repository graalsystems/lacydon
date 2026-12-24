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
 * Opens a DEDICATED JDBC connection, outside any pool: {@code LISTEN} and a session advisory lock
 * ({@code pg_try_advisory_lock}) only make sense on a connection that nobody else
 * borrows, and that lives as long as the listening or the lock.
 */
@FunctionalInterface
public interface JdbcConnections {

    Connection open() throws SQLException;
}
