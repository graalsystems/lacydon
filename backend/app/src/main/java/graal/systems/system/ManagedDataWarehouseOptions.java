package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.Getter;
import lombok.Setter;

import java.util.HashMap;
import java.util.Map;

@Getter
@Setter
public abstract class ManagedDataWarehouseOptions extends DataWarehouseOptions {
    private String instanceType;
    private Map<String, String> env = new HashMap<>();
    /**
     * Dedicated SQL engine (ADR 0100, lot 2: Trino with an infrastructure, Starburst): set by the SERVER at creation,
     * {@code <service>.<namespace>.svc}. Its presence is what makes a {@code trino} warehouse dedicated rather than a
     * schema of the platform's Trino; it never changes after creation (a PATCH that changes it is refused).
     */
    private String host;
    /** Dedicated SQL engine: the HTTPS port of the coordinator, set by the server. */
    private Integer port;
    /**
     * Dedicated SQL engine: the self-signed certificate (PEM, public) that graal generated for the coordinator.
     * graal-api verifies it (chain and host name); a client can pin it too.
     */
    private String tlsCertificate;
}
