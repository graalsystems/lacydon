package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.Data;

import java.io.Serializable;

/**
 * The result of {@code POST …/connections/{id}/test}: reachable or not, in how much time, and what
 * the server said about itself (product, version). A failure is NOT an HTTP error: it is a
 * result ({@code ok = false}) with a FIXED message, without the driver's raw text (addresses, existence
 * of a service).
 */
@Data
public class ConnectionTestResult implements Serializable {
    private boolean ok;
    private long latencyMs;
    private String message;
    /** Product and version announced by the server ("PostgreSQL 16.4", "OpenSSH_9.6"…). */
    private String server;
    /**
     * SFTP: the fingerprint of the OBSERVED host key. Without a pinned fingerprint, the test stops there, BEFORE
     * any authentication: the password never goes to a host that nobody has recognized.
     */
    private String hostKey;
}
