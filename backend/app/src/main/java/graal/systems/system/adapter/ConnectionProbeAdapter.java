package graal.systems.system.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.ConnectionInspection;
import graal.systems.system.ConnectionTestResult;
import graal.systems.system.DataConnection;
import graal.systems.system.DataWarehouse;

/**
 * Reaching a connection to test or inspect it (F1.8, lot L07). One implementation per family
 * ({@link #supports}): databases over JDBC ({@code system.sql}), SFTP, REST API and HDFS
 * ({@code system.connection}). The methods BLOCK (network, drivers): the domain calls them through
 * {@code Blocking.call}, never on an event loop.
 *
 * <p>{@code secret} is the OPENED value of the linked secret (password, private key, token), or
 * {@code null}; an implementation never logs it and never returns it in any message.</p>
 */
public interface ConnectionProbeAdapter {

    boolean supports(String type);

    /** Whether the JDBC driver {@code driverClass} is installed, in the image or in the drivers directory. */
    default boolean hasDriver(String driverClass) {
        return false;
    }

    /**
     * The destination guard ALONE (policy {@code graal.connections.allowed-cidrs}), without sending anything:
     * the test of an {@code http} connection by a run ({@code ConnectionTestRunInputPort}) goes through it
     * BEFORE any launch. BLOCKS (DNS resolution). Raises {@code CONNECTION_INVALID} on a refused destination;
     * nothing by default.
     */
    default void checkDestination(DataConnection connection) {
    }

    ConnectionTestResult test(DataConnection connection, String secret);

    ConnectionInspection inspect(DataConnection connection, String secret, String object, int limit);

    /**
     * A connection that designates a MANAGED warehouse of the tenant (ADR 0108), read and authorized by the
     * domain: the destination is that of the warehouse ({@code <service>.<namespace>.svc}, managed warehouse
     * policy) and the TLS trust is ITS pinned certificate, never {@code allowed-cidrs}. By default: refused (a
     * family that cannot reach a managed warehouse does not fall back to the ordinary rule).
     */
    default ConnectionTestResult test(DataConnection connection, String secret, DataWarehouse managedWarehouse) {
        if (managedWarehouse == null) {
            return test(connection, secret);
        }
        throw new graal.systems.core.FeatureDisabledException("connection.managed." + connection.getType());
    }

    /** See {@link #test(DataConnection, String, DataWarehouse)}. */
    default ConnectionInspection inspect(DataConnection connection, String secret, String object, int limit, DataWarehouse managedWarehouse) {
        if (managedWarehouse == null) {
            return inspect(connection, secret, object, limit);
        }
        throw new graal.systems.core.FeatureDisabledException("connection.managed." + connection.getType());
    }

    /** Schema and preview of a file already read (S3 bucket): {@code name} gives the format by its extension. */
    default ConnectionInspection preview(String name, byte[] content, int limit) {
        throw new UnsupportedOperationException("preview");
    }
}
